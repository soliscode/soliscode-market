/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import java.nio.ByteOrder;
import java.util.Collection;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.Supplier;

import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.session.OrderEntryOrigin;
import com.soliscode.market.session.OrderEntryProtocol;
import com.soliscode.market.session.OrderEntrySessions;
import com.soliscode.market.session.OrderEntrySessions.Gate;
import com.soliscode.market.session.OrderEntrySessions.Registration;
import com.soliscode.market.session.OrderEntrySink;
import com.soliscode.market.session.QueuedRequest;
import com.soliscode.market.session.ThrottleHost;
import com.soliscode.market.session.fixp.sbe.session.generated.MessageHeaderDecoder;

/// The per-session behaviour a FIXP session shares with a FIX one (Feature 042 design §3.3, §4.3,
/// §6; tech design decisions 9, 13, 15), as the acceptor's [FixpApplicationHandler] and
/// [FixpSessionListener]:
///
/// - **Registration (Rule SET-2).** At each Establish the configured session is registered with the
///   FIX acceptor's [OrderEntrySessions]: a venue-internal session id from its allocator, so that the
///   session id an order id carries names one sink whatever its protocol; the participant id; the
///   rate-limit state from the session's settings and its firm's.
/// - **Catalog (Feature 034).** A message of a type the venue's feature catalog does not enable (a
///   mass cancel without `MASS_OPERATIONS.MASS_CANCEL`) is refused before the throttle counts it, as
///   FIX's gate refuses its 35=q, with the [FixpThrottleReplies]' BusinessMessageReject.
/// - **Throttle (Rules THR-1, THR-2).** Each application message is weighed as its FIX counterpart
///   (templates 1 to 4 as `D`, `F`, `G`, `q`, design §5.2) and gated before it reaches the request
///   handler. A queued message is accepted and its number held as queued ([FixpSession#queued]);
///   released, it reaches the handler and its number counts as applied; rejected, it gets the
///   [FixpThrottleReplies]' reject; a disconnect ends the connection with Terminate
///   (UnspecifiedError, `Rate limit exceeded`).
/// - **Disconnect (Rule SET-3, design §3.3).** When an established connection ends, for whatever
///   reason, the session's queue is discarded and `highestAccepted` falls back below the oldest
///   number discarded, so that the client's resends from there are taken; then cancel on disconnect runs as
///   for FIX, and the session id is released.
/// - **Sinks (design §4.2).** One [FixpSessionSink] per configured session, given to the outbound
///   poller through [#sink(int)] and [#sink(String)] (T-0439 composes them with FIX's).
///
/// Thread safety: [#onMessage], [#onEstablished] and [#onDisconnected] on the acceptor's thread,
/// which runs the throttle. [#sink(int)] and [#sink(String)] on any thread: the sinks by session id
/// are an atomic array (session ids are 16-bit), so a lookup allocates nothing.
public final class FixpOrderEntry implements FixpApplicationHandler, FixpSessionListener {

    /// The Terminate text of the throttle's disconnect (design §3.5).
    public static final String RATE_LIMIT_EXCEEDED = "Rate limit exceeded";

    /// The Terminate text when a message released from the throttle's queue fails.
    public static final String PROCESSING_FAILED = "Processing failed";

    /// The Terminate text when the session cannot be registered at its Establish.
    public static final String REGISTRATION_FAILED = "Session registration failed";

    /// The NewOrderSingle's template id (design §5.2), weighed as `D`.
    public static final int NEW_ORDER_SINGLE = 1;

    /// The OrderCancelRequest's template id, weighed as `F`.
    public static final int ORDER_CANCEL_REQUEST = 2;

    /// The OrderCancelReplaceRequest's template id, weighed as `G`.
    public static final int ORDER_CANCEL_REPLACE_REQUEST = 3;

    /// The OrderMassCancelRequest's template id, weighed as `q`.
    public static final int ORDER_MASS_CANCEL_REQUEST = 4;

    private static final Logger LOG = LoggerFactory.getLogger(FixpOrderEntry.class);
    private static final int SESSION_IDS = 1 << 16;
    private static final int TEMPLATE_ID_OFFSET = Sofh.HEADER_LENGTH + MessageHeaderDecoder.templateIdEncodingOffset();

    private final OrderEntrySessions orderEntrySessions;
    private final FixpApplicationHandler requests;
    private final FixpThrottleReplies replies;
    private final IdentityHashMap<FixpSession, Binding> bindings = new IdentityHashMap<>();
    private final Map<String, FixpSessionSink> sinksByCompId;
    private final AtomicReferenceArray<@Nullable FixpSessionSink> sinksById = new AtomicReferenceArray<>(SESSION_IDS);
    private final QueuedRequest arriving = new QueuedRequest();

    /// Creates the per-session behaviour of the configured FIXP sessions.
    ///
    /// @param orderEntrySessionsArg the FIX acceptor's sessions
    ///     ([com.soliscode.market.session.ArtioMarketAcceptor#orderEntrySessions])
    /// @param sessions the configured FIXP sessions, those the acceptor is given
    /// @param requestsArg takes each application message the throttle lets through or releases
    /// @param repliesArg the throttle's replies
    /// @param encoders makes each sink's report encoder
    public FixpOrderEntry(final OrderEntrySessions orderEntrySessionsArg, final Collection<FixpSession> sessions,
            final FixpApplicationHandler requestsArg, final FixpThrottleReplies repliesArg,
            final Supplier<FixpReportEncoder> encoders) {
        this.orderEntrySessions = orderEntrySessionsArg;
        this.requests = requestsArg;
        this.replies = repliesArg;
        Map<String, FixpSessionSink> byCompId = new HashMap<>();
        for (final FixpSession session : sessions) {
            FixpSessionSink sink = new FixpSessionSink(session, encoders.get());
            bindings.put(session, new Binding(sink));
            byCompId.put(session.compId(), sink);
        }
        this.sinksByCompId = Map.copyOf(byCompId);
    }

    /// Returns the sink of the FIXP session an order's session id names.
    ///
    /// @param sessionId the venue-internal session id
    /// @return the sink of the session established with that id, or `null`
    public @Nullable OrderEntrySink sink(final int sessionId) {
        return sessionId > 0 && sessionId < SESSION_IDS ? sinksById.get(sessionId) : null;
    }

    /// Returns the sink of a configured FIXP session, established or not.
    ///
    /// @param participantCompId the client CompID
    /// @return the sink, or `null` if the CompID names no configured FIXP session
    public @Nullable OrderEntrySink sink(final String participantCompId) {
        return sinksByCompId.get(participantCompId);
    }

    @Override
    public void onEstablished(final FixpSession session) {
        Binding binding = binding(session);
        if (binding.registration != null) {
            disconnected(session, binding);
        }
        SessionHost host = new SessionHost(session);
        Registration registration;
        try {
            registration = orderEntrySessions.register(session.info(),
                    "FIXP:" + session.info().senderCompId() + "->" + session.compId(), host);
        } catch (final RuntimeException e) {
            LOG.error("FIXP {}: registering the session failed; ending the connection", session.compId(), e);
            FixpConnection connection = session.connection();
            if (connection != null) {
                connection.terminate(REGISTRATION_FAILED);
            }
            return;
        }
        binding.registration = registration;
        binding.host = host;
        session.origin(new OrderEntryOrigin(registration.sessionId(), session.info().firmId(), session.compId(),
                binding.sink));
        session.lowestQueued(registration::lowestQueuedSeqNumAbove);
        sinksById.set(registration.sessionId(), binding.sink);
        binding.sink.live(true);
    }

    @Override
    public void onDisconnected(final FixpSession session) {
        Binding binding = binding(session);
        if (binding.registration != null) {
            disconnected(session, binding);
        }
    }

    private void disconnected(final FixpSession session, final Binding binding) {
        Registration registration = binding.registration;
        SessionHost host = binding.host;
        binding.registration = null;
        binding.host = null;
        session.origin(null);
        binding.sink.live(false);
        if (host != null) {
            host.ended = true;
        }
        session.discardQueued();
        if (registration != null) {
            sinksById.compareAndSet(registration.sessionId(), binding.sink, null);
            orderEntrySessions.disconnected(registration);
        }
    }

    @Override
    public void onMessage(final FixpSession session, final long seqNo, final int templateId,
            final DirectBuffer buffer, final int offset, final int length) {
        Registration registration = binding(session).registration;
        long messageType = messageType(templateId);
        if (registration == null) {
            // the registration failed and the connection is ending: nothing is applied without it
            session.refused(seqNo);
            return;
        }
        if (SbeRequestViews.shortBlock(templateId, buffer, offset)) {
            // a decoding error before any gate (design §9): the connection ends, the message not accepted
            session.refused(seqNo);
            LOG.warn("FIXP {}: message {} (template {}) has a block shorter than its template's", session.compId(),
                    seqNo, templateId);
            FixpConnection connection = session.connection();
            if (connection != null) {
                connection.terminate(FixpOrderRequests.BLOCK_TOO_SHORT);
            }
            return;
        }
        // Feature 034: a type the venue's catalog does not enable is refused before the throttle, as on FIX
        String refusal = orderEntrySessions.catalogRefusal(messageType);
        if (refusal != null) {
            if (!replies.unsupported(session, seqNo, templateId, refusal)) {
                session.refused(seqNo);
            }
            return;
        }
        QueuedRequest request = arriving.set(OrderEntryProtocol.FIXP, buffer, offset, length, messageType, seqNo);
        Gate gate = registration.arrive(request);
        if (gate == Gate.QUEUED) {
            session.queued(seqNo);
        } else if (gate == Gate.REFUSED || !session.isLive()) {
            // refused, or the queue's release ahead of it has just ended the connection: not taken
            session.refused(seqNo);
        } else if (gate == Gate.PASS) {
            requests.onMessage(session, seqNo, templateId, buffer, offset, length);
            if (registration.afterMessage(request)) {
                session.queued(seqNo);
            }
        }
    }

    private Binding binding(final FixpSession session) {
        Binding binding = bindings.get(session);
        if (binding == null) {
            throw new IllegalArgumentException("FIXP " + session.compId() + ": not one of the acceptor's sessions");
        }
        return binding;
    }

    /// The packed FIX `MsgType` a template is weighed as (Rule THR-1), or 0 for one the throttle does
    /// not count.
    static long messageType(final int templateId) {
        return switch (templateId) {
            case NEW_ORDER_SINGLE -> 'D';
            case ORDER_CANCEL_REQUEST -> 'F';
            case ORDER_CANCEL_REPLACE_REQUEST -> 'G';
            case ORDER_MASS_CANCEL_REQUEST -> 'q';
            default -> 0L;
        };
    }

    private static int templateId(final QueuedRequest request) {
        return request.buffer().getShort(request.offset() + TEMPLATE_ID_OFFSET, ByteOrder.LITTLE_ENDIAN) & 0xFFFF;
    }

    /// A configured session's sink and, while a connection is established, its registration.
    private static final class Binding {
        private final FixpSessionSink sink;
        private @Nullable Registration registration;
        private @Nullable SessionHost host;

        Binding(final FixpSessionSink sinkArg) {
            this.sink = sinkArg;
        }
    }

    /// The throttle's host for one established connection. A message released or rejected from the
    /// queue once the connection is ending (a Terminate written, not yet flushed) is discarded, as
    /// the queue is at the connection's end (design §3.3). Once the connection has ended the host
    /// does nothing, so that a reply meant for it never reaches the next one.
    private final class SessionHost implements ThrottleHost {
        private final FixpSession session;
        private boolean ended;

        SessionHost(final FixpSession sessionArg) {
            this.session = sessionArg;
        }

        @Override
        public void process(final QueuedRequest request) {
            if (ended) {
                return;
            }
            if (!session.isLive()) {
                // the connection is ending: the message is discarded, its resend taken (design §3.3)
                session.dropped(request.seqNum());
                return;
            }
            try {
                requests.onMessage(session, request.seqNum(), templateId(request), request.buffer(), request.offset(),
                        request.length());
            } catch (final RuntimeException e) {
                // as a failure handling an arriving frame closes its connection: the message is not
                // taken, and the queue behind it is dropped as the connection ends
                LOG.error("FIXP {}: a released message ({}) failed; ending the connection", session.compId(),
                        request.seqNum(), e);
                session.dropped(request.seqNum());
                FixpConnection connection = session.connection();
                if (connection != null) {
                    connection.terminate(PROCESSING_FAILED);
                }
                return;
            }
            if (session.takeRefused(request.seqNum())) {
                // the handler's reject was not stored (the store failed): not accepted
                session.dropped(request.seqNum());
            } else {
                session.taken(request.seqNum());
            }
        }

        @Override
        public void reject(final QueuedRequest request, final String text) {
            if (ended) {
                return;
            }
            if (!session.isLive()) {
                session.dropped(request.seqNum());
                return;
            }
            LOG.warn("Rate limit: FIXP {} message {} (template {}) rejected: {}", session.compId(), request.seqNum(),
                    templateId(request), text);
            if (replies.reject(session, request.seqNum(), templateId(request), request.buffer(), request.offset(),
                    request.length(), text)) {
                session.taken(request.seqNum());
            } else {
                // the reject is not stored and the connection ends: the message is not accepted,
                // whether it arrived now or was the queue's head
                session.dropped(request.seqNum());
                session.refused(request.seqNum());
            }
        }

        @Override
        public void dropped(final QueuedRequest request) {
            LOG.warn("Rate limit: FIXP {} message {} (template {}) dropped without reply", session.compId(),
                    request.seqNum(), templateId(request));
        }

        @Override
        public void warn(final String text) {
            if (!ended) {
                replies.warn(session, text);
            }
        }

        @Override
        public long logout(final String text) {
            FixpConnection connection = session.connection();
            if (ended || connection == null) {
                return -1L;
            }
            connection.terminate(RATE_LIMIT_EXCEEDED);
            return 0L;
        }
    }
}
