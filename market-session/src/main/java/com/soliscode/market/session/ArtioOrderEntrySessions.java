/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntSupplier;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.features.CatalogValue;
import com.soliscode.market.api.features.FeatureRejectText;
import com.soliscode.market.api.features.FeatureSetHolder;
import com.soliscode.market.session.SessionRegistry.SessionInfo;
import com.soliscode.market.session.features.SessionMsgTypeFeatureMap;

/// The FIX acceptor's [OrderEntrySessions] (Feature 042, T-0443): another protocol's session is
/// registered and ended as [ArtioMarketAcceptor] registers and ends a FIX order-entry session, with
/// the acceptor's allocator, session registry, participant ids, rate-limit states, throttle and
/// cancel on disconnect. Its session ids are kept in a set the allocator skips, as it skips the FIX
/// sessions' and those of a pending cancel-all.
///
/// Thread safety: every call on the order-entry library poller's thread.
final class ArtioOrderEntrySessions implements OrderEntrySessions {

    private static final Logger LOG = LoggerFactory.getLogger(ArtioOrderEntrySessions.class);

    private final IntSupplier allocator;
    /// T-0543: where a session's logon and logoff entries go; `null` until [#entriesVia].
    private @Nullable SessionDispatcher entries;
    /// T-0543: the sessions that have a logon entry and no logoff entry yet.
    private final Set<Integer> entered = ConcurrentHashMap.newKeySet();
    /// T-0513: the logon entries that wait for their session's reports (on a matching cluster), by
    /// the session's number, each with the number of its registration. A session's end takes its
    /// entry away. Guarded by this object's lock.
    private final Map<Integer, Long> awaited = new HashMap<>();
    private long awaitedNumber;
    private final Set<Integer> otherProtocolIds;
    private final SessionRegistry sessionRegistry;
    private final @Nullable ParticipantIdAllocator participantIdAllocator;
    private final Map<Integer, Integer> participantIdBySessionId;
    private final @Nullable SessionRateLimitContextFactory rateLimitContextFactory;
    private final Map<Integer, SessionRateLimitContext> rateLimitContextBySessionId;
    private final @Nullable ArtioThrottle throttle;
    private final CancelOnDisconnectHandler cancelOnDisconnect;
    private final FeatureSetHolder featureSet;

    /// Creates the sessions of the acceptor's collaborators.
    ///
    /// @param allocatorArg the acceptor's session-id allocator, which skips `otherProtocolIdsArg`
    /// @param otherProtocolIdsArg the ids of the registered sessions of other protocols
    /// @param sessionRegistryArg the session registry
    /// @param participantIdAllocatorArg the participant-id allocator, or `null`
    /// @param participantIdBySessionIdArg the acceptor's participant id per session id
    /// @param rateLimitContextFactoryArg the rate-limit state factory, or `null`
    /// @param rateLimitContextBySessionIdArg the acceptor's rate-limit state per session id
    /// @param throttleArg the throttle, or `null`
    /// @param cancelOnDisconnectArg cancel on disconnect
    /// @param featureSetArg the venue's feature catalog
    ArtioOrderEntrySessions(final IntSupplier allocatorArg, final Set<Integer> otherProtocolIdsArg,
            final SessionRegistry sessionRegistryArg, final @Nullable ParticipantIdAllocator participantIdAllocatorArg,
            final Map<Integer, Integer> participantIdBySessionIdArg,
            final @Nullable SessionRateLimitContextFactory rateLimitContextFactoryArg,
            final Map<Integer, SessionRateLimitContext> rateLimitContextBySessionIdArg,
            final @Nullable ArtioThrottle throttleArg, final CancelOnDisconnectHandler cancelOnDisconnectArg,
            final FeatureSetHolder featureSetArg) {
        this.allocator = allocatorArg;
        this.otherProtocolIds = otherProtocolIdsArg;
        this.sessionRegistry = sessionRegistryArg;
        this.participantIdAllocator = participantIdAllocatorArg;
        this.participantIdBySessionId = participantIdBySessionIdArg;
        this.rateLimitContextFactory = rateLimitContextFactoryArg;
        this.rateLimitContextBySessionId = rateLimitContextBySessionIdArg;
        this.throttle = throttleArg;
        this.cancelOnDisconnect = cancelOnDisconnectArg;
        this.featureSet = featureSetArg;
    }

    @Override
    public @Nullable String catalogRefusal(final long messageType) {
        if (messageType == 0L) {
            return null;
        }
        CatalogValue gated = SessionMsgTypeFeatureMap.lookup(msgType(messageType));
        return gated != null && !featureSet.supports(gated) ? FeatureRejectText.forValue(gated) : null;
    }

    /// T-0543: sets where a session's logon and logoff entries go; nowhere until then.
    ///
    /// @param dispatcher the dispatcher to the matching shards
    void entriesVia(final SessionDispatcher dispatcher) {
        this.entries = dispatcher;
    }

    /// T-0543 (ADR 056, section 2): the logon entry of a session, once, and only when its participant
    /// is connected. A session that a spare takes over offline is registered while its participant
    /// is away: it is logged off in the log until the participant's own Logon, so that the replica
    /// keeps its reports.
    ///
    /// @param connected whether the participant is connected
    /// @param sessionId the session's number, or `null` for a session that has none
    /// @param participantCompId the participant's CompID
    /// @param clientSequence the number of the client's Logon, or 0
    void logon(final boolean connected, final @Nullable Integer sessionId, final String participantCompId,
            final long clientSequence) {
        if (connected && sessionId != null) {
            entry(true, sessionId, participantCompId, clientSequence);
        }
    }

    /// T-0543 (ADR 056, section 2): a session's logon and its logoff are log entries in every
    /// matching shard: the session's `SenderCompID` and the number that this gateway uses for it in
    /// its commands. A transport that is not a matching cluster's keeps none. A logoff goes before
    /// the session's cancel on disconnect, so that the cancels' reports are after it.
    ///
    /// @param logon `true` for a logon, `false` for a logoff
    /// @param sessionId the session's number
    /// @param participantCompId the participant's CompID, as its orders' client blocks have it
    /// @param clientSequence the number of the client's Logon, or 0
    synchronized void entry(final boolean logon, final int sessionId, final String participantCompId,
            final long clientSequence) {
        if (!logon) {
            awaited.remove(sessionId); // T-0513: a logon entry that still waits is not sent after this
        }
        // One logon entry for a session, and a logoff only for a session that has one.
        if (logon ? !entered.add(sessionId) : !entered.remove(sessionId)) {
            return;
        }
        SessionDispatcher dispatcher = entries;
        try {
            if (dispatcher != null && !dispatcher.dispatchSession(logon, sessionId, participantCompId,
                    Math.max(clientSequence, 0L))) {
                LOG.error("The {} entry of session {} ({}) was not taken by every matching shard",
                        logon ? "logon" : "logoff", sessionId, participantCompId);
            }
        } catch (final RuntimeException e) {
            // The entry's failure must not keep the session from its registration or, at a
            // disconnect, from its cancel on disconnect.
            LOG.error("The {} entry of session {} ({}) failed", logon ? "logon" : "logoff", sessionId,
                    participantCompId, e);
        }
    }

    /// T-0513 (ADR 056, section 5): a session's logon entry that is sent later, once the reports
    /// that wait for the session are sent. The work that is returned sends it, unless the session
    /// has ended since ([#entry] with a logoff) or has been registered again: a logon entry after
    /// the session's end would say that a session is on which is gone, with no logoff to follow.
    ///
    /// @param sessionId the session's number
    /// @param participantCompId the participant's CompID
    /// @param clientSequence the number of the client's Logon
    /// @return the work that sends the entry
    synchronized Runnable logonLater(final int sessionId, final String participantCompId,
            final long clientSequence) {
        final long number = ++awaitedNumber;
        awaited.put(sessionId, number);
        return () -> later(sessionId, number, participantCompId, clientSequence);
    }

    private synchronized void later(final int sessionId, final long number, final String participantCompId,
            final long clientSequence) {
        if (awaited.remove(sessionId, number)) {
            entry(true, sessionId, participantCompId, clientSequence);
        }
    }

    @Override
    public Registration register(final SessionInfo info, final String sessionKey, final ThrottleHost host) {
        int sessionId = allocator.getAsInt();
        otherProtocolIds.add(sessionId);
        try {
            sessionRegistry.bindSessionId(sessionId, info);
            int participantId = 0;
            if (participantIdAllocator != null) {
                participantId = participantIdAllocator.allocateOrGet(info.targetCompId());
                participantIdBySessionId.put(sessionId, participantId);
            }
            Limits limits = null;
            if (rateLimitContextFactory != null && throttle != null) {
                SessionRateLimitContext ctx = rateLimitContextFactory.create(info.senderCompId(),
                        info.targetCompId(), sessionKey);
                rateLimitContextBySessionId.put(sessionId, ctx);
                throttle.register(sessionId, host, ctx);
                limits = new Limits(throttle, Objects.requireNonNull(throttle.entry(sessionId), "just registered"),
                        ctx);
            }
            LOG.info("Session logged on: {} intSessionId={}", sessionKey, sessionId);
            entry(true, sessionId, info.targetCompId(), 0L); // T-0543
            return new Handle(info, sessionKey, sessionId, participantId, limits);
        } catch (final RuntimeException e) {
            release(sessionId);
            throw e;
        }
    }

    /// Undoes a registration's state: the rate-limit state and the throttle's entry, the participant
    /// id, the registry binding, the id.
    private void release(final int sessionId) {
        rateLimitContextBySessionId.remove(sessionId);
        if (throttle != null) {
            throttle.unregister(sessionId);
        }
        participantIdBySessionId.remove(sessionId);
        sessionRegistry.unbindSessionId(sessionId);
        otherProtocolIds.remove(sessionId);
    }

    @Override
    public void disconnected(final Registration registration) {
        if (!(registration instanceof Handle handle) || handle.ended) {
            return;
        }
        handle.ended = true;
        handle.passed = null;
        int sessionId = handle.sessionId;
        rateLimitContextBySessionId.remove(sessionId);
        if (throttle != null) {
            throttle.unregister(sessionId);
        }
        participantIdBySessionId.remove(sessionId);
        sessionRegistry.unbindSessionId(sessionId);
        try {
            // T-0543: the logoff entry first, so that the cancel on disconnect's reports are after it.
            entry(false, sessionId, handle.info.targetCompId(), 0L);
            cancelOnDisconnect.onDisconnect(sessionId, handle.info.senderCompId(), handle.info.targetCompId());
        } finally {
            // after cancel on disconnect, whose pending cancel-all keeps the id from the allocator
            otherProtocolIds.remove(sessionId);
        }
        LOG.info("Session disconnected: {} intSessionId={}", handle.sessionKey, sessionId);
    }

    /// The `MsgType` of a packed one, without a new string for the order-entry types.
    private static String msgType(final long packed) {
        return switch ((int) packed) {
            case 'D' -> "D";
            case 'F' -> "F";
            case 'G' -> "G";
            case 'q' -> "q";
            default -> ArtioMarketAcceptor.msgTypeToString(packed);
        };
    }

    /// A registered session's throttle, its entry and its rate-limit state.
    private record Limits(ArtioThrottle throttle, ArtioThrottle.Entry entry, SessionRateLimitContext ctx) {
    }

    /// One registered session. The type of the message [#arrive] passed is kept for
    /// [#afterMessage], which follows it on the same thread.
    private static final class Handle implements Registration {
        private final SessionInfo info;
        private final String sessionKey;
        private final int sessionId;
        private final int participantId;
        private final @Nullable Limits limits;
        private @Nullable String passed;
        private boolean ended;

        Handle(final SessionInfo infoArg, final String sessionKeyArg, final int sessionIdArg,
                final int participantIdArg, final @Nullable Limits limitsArg) {
            this.info = infoArg;
            this.sessionKey = sessionKeyArg;
            this.sessionId = sessionIdArg;
            this.participantId = participantIdArg;
            this.limits = limitsArg;
        }

        @Override
        public int sessionId() {
            return sessionId;
        }

        @Override
        public int participantId() {
            return participantId;
        }

        @Override
        public @Nullable SessionRateLimitContext rateLimitContext() {
            Limits l = limits;
            return l != null ? l.ctx() : null;
        }

        @Override
        public long lowestQueuedSeqNumAbove(final long seqNum) {
            Limits l = limits;
            return l == null ? QueuedRequest.NO_SEQ_NUM : l.ctx().queue().seqNumAbove(seqNum);
        }

        @Override
        public Gate arrive(final QueuedRequest request) {
            passed = null;
            Limits l = limits;
            if (l == null || ended) {
                return Gate.PASS;
            }
            l.throttle().beforeArrival(l.entry());
            if (l.ctx().disconnecting()) {
                // the throttle is ending the session (its drain may just have): nothing more is taken
                LOG.warn("Rate limit: {} message {} not taken: the venue is ending the session", sessionKey,
                        request.seqNum());
                return Gate.REFUSED;
            }
            String msgType = request.messageType() == 0L ? null : msgType(request.messageType());
            if (msgType == null || !l.throttle().counts(msgType)) {
                return Gate.PASS;
            }
            int queued = l.ctx().queue().size();
            if (!l.throttle().gate(l.entry(), request, msgType)) {
                passed = msgType;
                return Gate.PASS;
            }
            return l.ctx().queue().size() > queued ? Gate.QUEUED : Gate.TAKEN;
        }

        @Override
        public boolean afterMessage(final QueuedRequest request) {
            String msgType = passed;
            passed = null;
            Limits l = limits;
            if (msgType == null || l == null) {
                return false;
            }
            int queued = l.ctx().queue().size();
            l.throttle().afterMessage(l.entry(), request, msgType);
            return l.ctx().queue().size() > queued;
        }
    }
}
