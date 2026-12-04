/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.RealTime;
import com.soliscode.market.api.fixoe.spi.OeCancelRejectView;
import com.soliscode.market.api.fixoe.spi.OeExecReportView;
import com.soliscode.market.api.fixoe.spi.OeExecType;
import com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin;
import com.soliscode.market.api.fixoe.spi.OeMassCancelReportView;
import com.soliscode.market.api.fixoe.spi.OeRejectView;
import com.soliscode.market.api.fixoe.spi.OeThrottleExtension;
import com.soliscode.market.api.fixoe.spi.OeUserNotificationView;
import com.soliscode.market.api.fixoe.spi.OeUserResponseView;
import com.soliscode.market.session.fixoe.MutableOeExecReportView;
import com.soliscode.market.session.fixoe.OeArtioFixFramer;
import com.soliscode.market.session.fixoe.OeSessionDialects;
import com.soliscode.market.session.fixoe.OeSessionDialects.Dialect;

import uk.co.real_logic.artio.CommonConfiguration;
import uk.co.real_logic.artio.builder.Encoder;
import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.Session;

/// Sends the order-entry application messages a dialect plugin encodes (F-040 / ADR-036, Rules
/// ENC-1 / ENC-2): the plugin writes the message body, [OeArtioFixFramer] adds the session
/// header and trailer, and the frame goes out through [SessionOutboundWriter], which assigns
/// the sequence number and sends under the session's send lock.
///
/// T-0181 (Rule NEG-3): one instance serves every dialect. Each send looks the session's dialect up
/// in [OeSessionDialects]: its plugin encodes the body, and the frame carries its `BeginString`
/// and, for FIXT.1.1, its `ApplVerID`. Each sending thread has its own body buffer and framer, so
/// the three threads that send order-entry messages (the Artio library
/// poll thread, the outbound event poller and the mass-cancel timeout thread) never share
/// state, and a send allocates nothing.
///
/// Thread safety: thread-safe.
public final class OeOutboundSender {

    /// Returned by the `send*` methods when the plugin could not encode the message. It is not
    /// [OrderEntrySink#NOT_STORED], which no FIX send returns: that stops a mass cancel.
    public static final long ENCODE_FAILED = OrderEntrySink.NOT_STORED + 1;

    /// Returned by the `send*` methods when the session is refused (T-0182: its version is not its
    /// dialect's). The message is dropped and logged, and sending it again does not help.
    public static final long SESSION_REFUSED = OrderEntrySink.NOT_STORED + 2;

    private static final Logger LOG = LoggerFactory.getLogger(OeOutboundSender.class);

    private static final long MSG_TYPE_EXECUTION_REPORT = '8';
    private static final long MSG_TYPE_ORDER_CANCEL_REJECT = '9';
    private static final long MSG_TYPE_BUSINESS_MESSAGE_REJECT = 'j';
    private static final long MSG_TYPE_ORDER_MASS_CANCEL_REPORT = 'r';
    private static final long MSG_TYPE_USER_NOTIFICATION = 'C' | ((long) 'B' << 8);
    private static final long MSG_TYPE_USER_RESPONSE = 'B' | ((long) 'F' << 8);
    /// T-0376 (Rule TX-6): `ThrottleStatus (1609)` 1, queued due to throttle limit exceeded.
    private static final int THROTTLE_STATUS_QUEUED = 1;
    private static final int FRAME_OVERHEAD_BYTES = 512;

    private final OeSessionDialects dialects;
    private final ThreadLocal<SendState> state;
    private final ThreadLocal<FixtEncodedMessage> encoded;
    /// T-0376: the requests released from the throttle's queue whose answer is still to be sent.
    private final ReleasedRequests released = new ReleasedRequests();

    /// Creates a sender for every session's dialect.
    ///
    /// @param dialectsArg the sessions' dialects
    public OeOutboundSender(final OeSessionDialects dialectsArg) {
        this(dialectsArg, CommonConfiguration.DEFAULT_SESSION_BUFFER_SIZE);
    }

    /// Creates a sender for sessions with a given buffer size.
    ///
    /// @param dialectsArg the sessions' dialects
    /// @param sessionBufferBytes the session buffer's size (`market.artio.engine.session-buffer-size`):
    ///        the largest message [#sendEncoded] sends
    public OeOutboundSender(final OeSessionDialects dialectsArg, final int sessionBufferBytes) {
        this.encoded = ThreadLocal.withInitial(() -> new FixtEncodedMessage(sessionBufferBytes));
        this.dialects = dialectsArg;
        final int bodyCapacity = dialectsArg.maxBodyBytes();
        this.state = ThreadLocal.withInitial(() -> new SendState(bodyCapacity));
    }

    /// Creates a sender for one dialect, which every session uses.
    ///
    /// @param pluginArg the dialect plugin that encodes the message bodies
    public OeOutboundSender(final OeFixFormatPlugin pluginArg) {
        this(OeSessionDialects.single(pluginArg));
    }

    /// Returns the sessions' dialects.
    ///
    /// @return the dialects
    public OeSessionDialects dialects() {
        return dialects;
    }

    /// Encodes and sends an `ExecutionReport`.
    ///
    /// @param session the Artio session
    /// @param view the report's content
    /// @return the Aeron position; negative on backpressure/failure; [#ENCODE_FAILED] if the
    ///         plugin could not encode it; [#SESSION_REFUSED] if the session is refused
    public long sendExecutionReport(final Session session, final OeExecReportView view) {
        return sendExecutionReport(session, view, false);
    }

    /// Encodes and sends an `ExecutionReport`, marked `PossResend=Y` if asked (T-0513, ADR 056
    /// section 5: a report that the gateway before this one may have sent).
    ///
    /// @param session the Artio session
    /// @param view the report's content
    /// @param possResend whether to mark the report `PossResend=Y`
    /// @return the Aeron position; negative on backpressure/failure; [#ENCODE_FAILED] if the
    ///         plugin could not encode it; [#SESSION_REFUSED] if the session is refused
    public long sendExecutionReport(final Session session, final OeExecReportView view, final boolean possResend) {
        Dialect bound = dialects.forSession(session.id());
        if (bound == null) {
            return refused(session, MSG_TYPE_EXECUTION_REPORT);
        }
        // T-0376: only a dialect with the throttle extension can have a released request to mark
        OeExecReportView report = possResend || bound.plugin().throttleExtension() == null ? view
                : throttleResponse(session, view);
        SendState s = state.get();
        Dialect d = s.use(bound);
        s.framer.possResend(possResend);
        try {
            return send(session, s, d.plugin().encodeExecutionReportBody(report, s.body, 0),
                    MSG_TYPE_EXECUTION_REPORT);
        } finally {
            s.framer.possResend(false);
        }
    }

    /// T-0376: the requests released from the throttle's queue whose answer is still to be sent.
    ///
    /// @return the marks
    public ReleasedRequests releasedRequests() {
        return released;
    }

    /// T-0376 (Rule TX-6): the report as it goes: with `ThrottleStatus=1`, and the request's
    /// `ThrottleInst`, when it answers a request released from the throttle's queue.
    private OeExecReportView throttleResponse(final Session session, final OeExecReportView view) {
        if (view.execType() == OeExecType.ORDER_STATUS) {
            return view; // a status report answers a status request, not the released one
        }
        int inst = released.take(session.id(), view.clOrdId());
        if (inst == ReleasedRequests.NOT_RELEASED) {
            return view;
        }
        if (!(view instanceof MutableOeExecReportView mutable)) {
            LOG.warn("The report of a released request to {} goes without ThrottleResponse: {}",
                    session.compositeKey(), view.getClass().getName());
            return view;
        }
        MutableOeExecReportView marked = mutable.copy();
        marked.throttleStatus(THROTTLE_STATUS_QUEUED);
        if (inst != SessionRateLimitContext.NO_THROTTLE_INST) {
            marked.throttleInst(inst);
        }
        return marked;
    }

    /// T-0376 (Rules TX-2, TX-4, TX-7): encodes and sends a `UserNotification (35=CB)` in the session's
    /// dialect, which must have the throttle extension.
    ///
    /// @param session the Artio session
    /// @param view the notification
    /// @return Artio's position, a negative back-pressure code, [#ENCODE_FAILED] or [#SESSION_REFUSED]
    public long sendUserNotification(final Session session, final OeUserNotificationView view) {
        Dialect bound = dialects.forSession(session.id());
        OeThrottleExtension extension = bound != null ? bound.plugin().throttleExtension() : null;
        if (bound == null || extension == null) {
            return refused(session, MSG_TYPE_USER_NOTIFICATION);
        }
        SendState s = state.get();
        s.use(bound);
        return send(session, s, extension.encodeUserNotificationBody(view, s.body, 0), MSG_TYPE_USER_NOTIFICATION);
    }

    /// T-0376 (Rule TX-3): encodes and sends a `UserResponse (35=BF)` in the session's dialect, which
    /// must have the throttle extension.
    ///
    /// @param session the Artio session
    /// @param view the response
    /// @return Artio's position, a negative back-pressure code, [#ENCODE_FAILED] or [#SESSION_REFUSED]
    public long sendUserResponse(final Session session, final OeUserResponseView view) {
        Dialect bound = dialects.forSession(session.id());
        OeThrottleExtension extension = bound != null ? bound.plugin().throttleExtension() : null;
        if (bound == null || extension == null) {
            return refused(session, MSG_TYPE_USER_RESPONSE);
        }
        SendState s = state.get();
        s.use(bound);
        return send(session, s, extension.encodeUserResponseBody(view, s.body, 0), MSG_TYPE_USER_RESPONSE);
    }

    /// Encodes and sends an `OrderCancelReject`.
    ///
    /// @param session the Artio session
    /// @param view the reject's content
    /// @return the Aeron position; negative on backpressure/failure; [#ENCODE_FAILED] if the
    ///         plugin could not encode it; [#SESSION_REFUSED] if the session is refused
    public long sendOrderCancelReject(final Session session, final OeCancelRejectView view) {
        return sendOrderCancelReject(session, view, false);
    }

    /// Encodes and sends an `OrderCancelReject`, marked `PossResend=Y` if asked (T-0513, ADR 056
    /// section 5: a reject that the gateway before this one may have sent).
    ///
    /// @param session the Artio session
    /// @param view the reject's content
    /// @param possResend whether to mark the reject `PossResend=Y`
    /// @return the Aeron position; negative on backpressure/failure; [#ENCODE_FAILED] if the
    ///         plugin could not encode it; [#SESSION_REFUSED] if the session is refused
    public long sendOrderCancelReject(final Session session, final OeCancelRejectView view,
            final boolean possResend) {
        Dialect bound = dialects.forSession(session.id());
        if (bound == null) {
            return refused(session, MSG_TYPE_ORDER_CANCEL_REJECT);
        }
        if (!possResend) {
            released.take(session.id(), view.clOrdId()); // T-0376: its answer, which has no ThrottleResponse
        }
        SendState s = state.get();
        Dialect d = s.use(bound);
        s.framer.possResend(possResend);
        try {
            return send(session, s, d.plugin().encodeOrderCancelRejectBody(view, s.body, 0),
                    MSG_TYPE_ORDER_CANCEL_REJECT);
        } finally {
            s.framer.possResend(false);
        }
    }

    /// Encodes and sends a `BusinessMessageReject`.
    ///
    /// @param session the Artio session
    /// @param view the reject's content
    /// @return the Aeron position; negative on backpressure/failure; [#ENCODE_FAILED] if the
    ///         plugin could not encode it
    public long sendBusinessReject(final Session session, final OeRejectView view) {
        Dialect bound = dialects.forSession(session.id());
        return bound != null ? sendBusinessReject(session, view, bound)
                : refused(session, MSG_TYPE_BUSINESS_MESSAGE_REJECT);
    }

    /// Encodes and sends a `BusinessMessageReject` in a given dialect: drop copy's own for a
    /// drop-copy session, whose ids overlap the order-entry sessions' (T-0181).
    ///
    /// @param session the Artio session
    /// @param view the reject's content
    /// @param dialect the dialect to encode it in
    /// @return the Aeron position; negative on backpressure/failure; [#ENCODE_FAILED] if the
    ///         plugin could not encode it
    public long sendBusinessReject(final Session session, final OeRejectView view, final Dialect dialect) {
        SendState s = state.get();
        Dialect d = s.use(dialect);
        return send(session, s, d.plugin().encodeBusinessRejectBody(view, s.body, 0),
                MSG_TYPE_BUSINESS_MESSAGE_REJECT);
    }

    /// Sends a message of a generated FIX 4.4 encoder on an order-entry session: one no dialect writes.
    /// On a session of a FIXT.1.1 dialect it is adapted and framed for it ([FixtEncodedMessage]), and on
    /// any other it is sent as it is. Never used for drop copy, whose session ids overlap.
    ///
    /// @param session the Artio session
    /// @param encoder the message, owned by the calling thread
    /// @return the Aeron position; negative on failure (back-pressure, a message too large for the
    ///         session buffer, or [#SESSION_REFUSED])
    public long sendEncoded(final Session session, final Encoder encoder) {
        Dialect bound = dialects.forSession(session.id());
        if (bound == null) {
            return refused(session, encoder.messageType());
        }
        return bound.isFixt() ? encoded.get().send(session, encoder, bound)
                : SessionOutboundWriter.send(session, encoder);
    }

    /// Encodes and sends an `OrderMassCancelReport (35=r)` in the session's dialect.
    ///
    /// @param session the session
    /// @param view the report
    /// @return Artio's position, a negative back-pressure code, [#ENCODE_FAILED] or [#SESSION_REFUSED]
    public long sendMassCancelReport(final Session session, final OeMassCancelReportView view) {
        Dialect bound = dialects.forSession(session.id());
        if (bound == null) {
            return refused(session, MSG_TYPE_ORDER_MASS_CANCEL_REPORT);
        }
        SendState s = state.get();
        Dialect d = s.use(bound);
        return send(session, s, d.plugin().encodeMassCancelReportBody(view, s.body, 0),
                MSG_TYPE_ORDER_MASS_CANCEL_REPORT);
    }

    private static long refused(final Session session, final long messageType) {
        LOG.warn("Dropped 35={} to order-entry session {}: no dialect is bound to it",
                ArtioMarketAcceptor.msgTypeToString(messageType),
                session.compositeKey());
        return SESSION_REFUSED;
    }

    private long send(final Session session, final SendState s, final int bodyLength, final long messageType) {
        if (bodyLength <= 0) {
            LOG.error("Order-entry dialect {} could not encode MsgType={} for session={}",
                    s.dialect, (char) messageType, session.compositeKey());
            return ENCODE_FAILED;
        }
        CompositeKey key = session.compositeKey();
        s.bodyLength = bodyLength;
        s.senderLength = ascii(key.localCompId(), s.sender);
        s.targetLength = ascii(key.remoteCompId(), s.target);
        return SessionOutboundWriter.sendNextInSequence(session, s, messageType);
    }

    private static int ascii(final String value, final byte[] into) {
        final int n = Math.min(value.length(), into.length);
        for (int i = 0; i < n; i++) {
            into[i] = (byte) value.charAt(i);
        }
        return n;
    }

    /// One thread's reusable buffers; also the frame handed to [SessionOutboundWriter].
    private static final class SendState implements SessionOutboundWriter.SequencedFrame {
        private static final int COMP_ID_CAPACITY = 256;

        private final byte[] body;
        private final byte[] sender = new byte[COMP_ID_CAPACITY];
        private final byte[] target = new byte[COMP_ID_CAPACITY];
        private final OeArtioFixFramer framer;
        private byte[] beginStringPrefix = new byte[0];
        private byte[] applVerId = new byte[0];
        private @Nullable Dialect dialect;
        private int bodyLength;
        private int senderLength;
        private int targetLength;

        SendState(final int bodyCapacity) {
            this.body = new byte[bodyCapacity];
            this.framer = new OeArtioFixFramer(bodyCapacity + FRAME_OVERHEAD_BYTES + 2 * COMP_ID_CAPACITY);
        }

        /// Frames this send in the dialect's `BeginString` and `ApplVerID`.
        Dialect use(final Dialect d) {
            dialect = d;
            beginStringPrefix = d.beginStringPrefix();
            applVerId = d.applVerId();
            return d;
        }

        @Override
        public void frame(final int seqNum) {
            framer.frame(body, 0, bodyLength, sender, 0, senderLength, target, 0, targetLength,
                    beginStringPrefix, applVerId, 0, applVerId.length, seqNum, RealTime.millis());
        }

        @Override
        public DirectBuffer buffer() {
            return framer.buffer();
        }

        @Override
        public int offset() {
            return framer.frameOffset();
        }

        @Override
        public int length() {
            return framer.frameLength();
        }
    }
}
