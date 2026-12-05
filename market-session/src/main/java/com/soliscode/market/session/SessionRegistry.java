/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import org.agrona.collections.Int2ObjectHashMap;
import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.RfqRole;
import com.soliscode.market.api.SessionProtocol;

/// Maps session SenderCompID/TargetCompID to firmId and session
/// metadata.
///
/// Used by `MarketAcceptor` on Logon, by `PreTradeValidator` for session
/// authorization, and (T-0311) by the RFQ engine's dealer policy for each
/// session's firm and RFQ role.
///
/// Thread safety: sessions are registered and unregistered at start-up and,
/// through the admin API, at runtime. The CompID index is a concurrent map, so
/// it may be read from any thread while that happens, and [#version] rises
/// after each change. The session-id and participant indexes are written by
/// the acceptor's logons and read on its thread, but for the participant →
/// session-id index ([#sessionIdForCompId]), concurrent since T-0308, which the
/// RFQ risk check reads on the RFQ engine thread.
///
/// **CompID convention.** `SessionInfo.senderCompId()` stores
/// the value returned by `sessionId.getSenderCompID()` on the
/// acceptor side -- i.e. the **server's** CompID (e.g. `"MARKET"`).
/// The `SessionInfo.targetCompId()` field stores the value
/// returned by `sessionId.getTargetCompID()` on the acceptor side
/// -- i.e. the **connecting client's** CompID (e.g. `"CLIENT1"`).
/// This matches the YAML wiring in `SessionRegistryConfiguration`
/// where `market.sessions[].sender-comp-id` is the acceptor's
/// CompID and `market.sessions[].target-comp-id` is the
/// connecting client's CompID.
///
/// Code that needs the client's identity (e.g. for firm-level
/// suspension or per-firm rate limiting) must read
/// `targetCompId()`, not `senderCompId()`. Code that needs the
/// lookup pair must use both. The accessor names match QFJ's
/// acceptor-side convention; do not conflate them with the
/// wire-protocol perspective where a message
/// `FROM CLIENT1 TO MARKET` carries `SenderCompID=CLIENT1`.
public final class SessionRegistry {

    private final Map<String, SessionInfo> byCompId = new ConcurrentHashMap<>();
    /// T-0311: raised after every register and unregister; see [#version].
    private final AtomicLong version = new AtomicLong();
    // Secondary index: integer sessionId -> SessionInfo
    private final Int2ObjectHashMap<SessionInfo> bySessionId =
            new Int2ObjectHashMap<>();
    // Feature 035 T1-5 bidirectional participant-CompID ↔ sessionId
    // mappings. The participant CompID is the value carried in the
    // FIX `SenderCompID` (tag 49) on inbound messages — i.e. the
    // connecting client's CompID, which is stored as `targetCompId`
    // on the acceptor side. The most-recent `sessionId` registered
    // for a given participant supersedes any older mapping so
    // ownership lookups by participant identity always resolve to
    // the live session.
    /// T-0308: concurrent, as the RFQ risk check reads it on the engine thread (a dealer's session).
    private final Map<String, Integer> sessionIdByParticipantCompId = new ConcurrentHashMap<>();
    private final Int2ObjectHashMap<String> participantCompIdBySessionId =
            new Int2ObjectHashMap<>();

    /// Creates an empty session registry.
    public SessionRegistry() {}

    /// Registers a session. The map key is
    /// "{senderCompId}/{targetCompId}".
    ///
    /// @param info the session metadata to register
    public void register(final SessionInfo info) {
        byCompId.put(key(info.senderCompId(), info.targetCompId()), info);
        version.incrementAndGet();
    }

    /// Removes a session from the by-compId index. Feature 031 Phase 4.1 —
    /// wired by `MembershipBootstrap` as the `onSessionRemoved` listener
    /// path so runtime session deletions drop out of the registry.
    ///
    /// @param senderCompId the acceptor CompID
    /// @param targetCompId the client CompID
    public void unregister(final String senderCompId, final String targetCompId) {
        byCompId.remove(key(senderCompId, targetCompId));
        version.incrementAndGet();
    }

    /// T-0311: a number raised after every change of the registered sessions, so that a reader
    /// that keeps facts drawn from them knows when to draw them again.
    ///
    /// @return the current version
    public long version() {
        return version.get();
    }

    /// T-0311: the registered sessions, as a copy.
    ///
    /// @return every registered session
    public List<SessionInfo> sessions() {
        return List.copyOf(byCompId.values());
    }

    /// Returns session info for the given compId pair, or `null`
    /// if unknown.
    ///
    /// @param senderCompId the acceptor (server) CompID
    /// @param targetCompId the client CompID
    /// @return the session info, or `null`
    public @Nullable SessionInfo get(
            final String senderCompId, final String targetCompId) {
        return byCompId.get(key(senderCompId, targetCompId));
    }

    /// Returns the firmId for the given compId pair, or `0` if
    /// unknown.
    ///
    /// @param senderCompId the acceptor (server) CompID
    /// @param targetCompId the client CompID
    /// @return the firm identifier, or `0`
    public int firmId(
            final String senderCompId, final String targetCompId) {
        SessionInfo info = get(senderCompId, targetCompId);
        return info != null ? info.firmId() : 0;
    }

    /// Returns `true` if a session is registered for the given
    /// compId pair.
    ///
    /// @param senderCompId the acceptor (server) CompID
    /// @param targetCompId the client CompID
    /// @return `true` if registered
    public boolean contains(
            final String senderCompId, final String targetCompId) {
        return byCompId.containsKey(key(senderCompId, targetCompId));
    }

    /// Returns the session info for the given TargetCompID
    /// regardless of which acceptor (SenderCompID) it is registered
    /// under. Useful for lookups that know only the client's CompID.
    /// Returns the first match; if the same TargetCompID is
    /// registered under multiple acceptors, callers should not rely
    /// on ordering.
    ///
    /// @param targetCompId the client CompID
    /// @return the session info, or `null`
    public @Nullable SessionInfo findByTargetCompId(
            final String targetCompId) {
        for (final SessionInfo info : byCompId.values()) {
            if (targetCompId.equals(info.targetCompId())) {
                return info;
            }
        }
        return null;
    }

    /// Associates the given integer sessionId (allocated at Logon)
    /// with session info. Called by `MarketAcceptor` after
    /// allocating the session id.
    ///
    /// Updates the bidirectional `participantCompId ↔ sessionId`
    /// mapping (Feature 035 T1-5): the new `sessionId` becomes the
    /// live mapping for `info.targetCompId()`; any previous
    /// `(participantCompId → sessionId)` for the same participant is
    /// superseded.
    ///
    /// @param sessionId the integer session identifier
    /// @param info the session metadata
    public void bindSessionId(final int sessionId, final SessionInfo info) {
        bySessionId.put(sessionId, info);
        String participantCompId = info.targetCompId();
        if (participantCompId != null) {
            // Drop any prior participant→sessionId binding so the
            // newest sessionId wins.
            Integer priorSessionId = sessionIdByParticipantCompId.put(
                    participantCompId, sessionId);
            if (priorSessionId != null && priorSessionId.intValue() != sessionId) {
                participantCompIdBySessionId.remove(priorSessionId.intValue());
            }
            participantCompIdBySessionId.put(sessionId, participantCompId);
        }
    }

    /// Removes the sessionId binding when the session disconnects.
    /// Also removes the bidirectional participant-CompID mapping
    /// for the disconnected session (Feature 035 T1-5).
    ///
    /// @param sessionId the integer session identifier
    public void unbindSessionId(final int sessionId) {
        bySessionId.remove(sessionId);
        String participantCompId = participantCompIdBySessionId.remove(sessionId);
        if (participantCompId != null) {
            // Only drop the participant→sessionId binding if it
            // still points to the disconnecting sessionId; a more
            // recent logon with the same participant CompID may
            // have already superseded it.
            Integer current = sessionIdByParticipantCompId.get(participantCompId);
            if (current != null && current.intValue() == sessionId) {
                sessionIdByParticipantCompId.remove(participantCompId);
            }
        }
    }

    /// Returns the participant `SenderCompID` (i.e. the connecting
    /// client's CompID, stored as `targetCompId` on the acceptor
    /// side) currently mapped to the given integer `sessionId`, or
    /// `null` if no mapping exists (Feature 035 T1-5).
    ///
    /// @param sessionId the integer session identifier
    /// @return the participant CompID, or `null`
    public @Nullable String compIdForSession(final int sessionId) {
        return participantCompIdBySessionId.get(sessionId);
    }

    /// Returns the most-recent integer `sessionId` registered for
    /// the given participant `SenderCompID`, or `-1` if no mapping
    /// exists (Feature 035 T1-5). Older sessions for the same
    /// participant are superseded by the live one on each
    /// subsequent [#bindSessionId(int, SessionInfo)] call.
    ///
    /// @param senderCompID the participant CompID (i.e. the FIX
    ///        `SenderCompID` carried on inbound messages)
    /// @return the live sessionId, or `-1` if not registered
    public int sessionIdForCompId(final String senderCompID) {
        Integer sid = sessionIdByParticipantCompId.get(senderCompID);
        return sid != null ? sid.intValue() : -1;
    }

    /// Returns session info by integer sessionId, or `null` if
    /// not bound.
    ///
    /// @param sessionId the integer session identifier
    /// @return the session info, or `null`
    public SessionInfo getBySessionId(final int sessionId) {
        return bySessionId.get(sessionId);
    }

    /// T-0353: the participant a session belongs to, by its CompID: the same on each of its logons,
    /// whose session ids differ. RFQ keeps a dealer's QuoteIDs under it ([RfqIds]). A session not bound
    /// is its own participant, under a key no CompID can equal (CompIDs are printable ASCII).
    ///
    /// @param sessionId the integer session identifier
    /// @return the participant's CompID, or a key of its own for a session not bound
    public String participantOf(final int sessionId) {
        SessionInfo info = bySessionId.get(sessionId);
        String compId = info != null ? info.targetCompId() : null;
        return compId != null && !compId.isEmpty() ? compId : "\u0000" + sessionId;
    }

    /// Returns `true` if the session identified by `sessionId` is
    /// authorized to trade the given instrument. If the
    /// allowed-instruments set is empty, all instruments are allowed.
    ///
    /// @param sessionId the integer session identifier
    /// @param instrumentId the instrument to check
    /// @return `true` if authorized
    public boolean isAuthorizedForInstrument(
            final int sessionId, final int instrumentId) {
        SessionInfo info = bySessionId.get(sessionId);
        if (info == null) {
            return false;
        }
        Set<Integer> allowed = info.allowedInstrumentIds();
        return allowed == null || allowed.isEmpty()
                || allowed.contains(instrumentId);
    }

    /// Returns the firmId for the given integer sessionId, or 0 if
    /// not bound.
    ///
    /// @param sessionId the integer session identifier
    /// @return the firm identifier, or `0`
    public int firmIdForSession(final int sessionId) {
        SessionInfo info = bySessionId.get(sessionId);
        return info != null ? info.firmId() : 0;
    }

    /// Returns the number of registered sessions.
    /// @return the registry size
    public int size() {
        return byCompId.size();
    }

    private static String key(final String sender, final String target) {
        return sender + "/" + target;
    }

    /// Metadata for a registered FIX session.
    ///
    /// @param senderCompId the acceptor (server) CompID
    /// @param targetCompId the client CompID
    /// @param firmId the firm identifier for the session
    /// @param sessionType the classification of the FIX session
    /// @param allowedInstrumentIds set of instrument IDs the session
    ///        may trade; empty means all allowed
    /// @param cancelOnDisconnect `true` if open orders should be
    ///        cancelled on disconnect
    /// @param rfqRole what the session may do in RFQ (T-0301, Feature 011 Rule RF-PR)
    /// @param rfqCancelOnDisconnect whether its RFQ quotes are withdrawn when it disconnects (T-0303,
    ///        Feature 011 Rule DC-2)
    /// @param protocol the wire protocol it logs on with (T-0439, Feature 042 Rule SET-1); `null` is
    ///        read as `FIX`
    /// @param gateway the gateway that serves it (T-0522, ADR 057 section 5); 0 or less is read as 1
    public record SessionInfo(
            String senderCompId,
            String targetCompId,
            int firmId,
            SessionType sessionType,
            // empty = all instruments allowed
            Set<Integer> allowedInstrumentIds,
            boolean cancelOnDisconnect,
            RfqRole rfqRole,
            boolean rfqCancelOnDisconnect,
            SessionProtocol protocol,
            int gateway
    ) {

        /// Reads a missing protocol as FIX, and a missing gateway as 1.
        public SessionInfo {
            if (protocol == null) {
                protocol = SessionProtocol.FIX;
            }
            if (gateway <= 0) {
                gateway = 1;
            }
        }

        /// A session as before T-0522: served by gateway 1.
        ///
        /// @param senderCompIdArg the acceptor CompID
        /// @param targetCompIdArg the client CompID
        /// @param firmIdArg the owning firm
        /// @param sessionTypeArg the session's function
        /// @param allowedInstrumentIdsArg the instruments it may trade; empty = all
        /// @param cancelOnDisconnectArg whether its orders are cancelled on disconnect
        /// @param rfqRoleArg what it may do in RFQ
        /// @param rfqCancelOnDisconnectArg whether its RFQ quotes are withdrawn when it disconnects
        /// @param protocolArg the wire protocol it logs on with
        public SessionInfo(final String senderCompIdArg, final String targetCompIdArg, final int firmIdArg,
                final SessionType sessionTypeArg, final Set<Integer> allowedInstrumentIdsArg,
                final boolean cancelOnDisconnectArg, final RfqRole rfqRoleArg,
                final boolean rfqCancelOnDisconnectArg, final SessionProtocol protocolArg) {
            this(senderCompIdArg, targetCompIdArg, firmIdArg, sessionTypeArg, allowedInstrumentIdsArg,
                    cancelOnDisconnectArg, rfqRoleArg, rfqCancelOnDisconnectArg, protocolArg, 1);
        }

        /// A session as before T-0439: a FIX session.
        ///
        /// @param senderCompIdArg the acceptor CompID
        /// @param targetCompIdArg the client CompID
        /// @param firmIdArg the owning firm
        /// @param sessionTypeArg the session's function
        /// @param allowedInstrumentIdsArg the instruments it may trade; empty = all
        /// @param cancelOnDisconnectArg whether its orders are cancelled on disconnect
        /// @param rfqRoleArg what it may do in RFQ
        /// @param rfqCancelOnDisconnectArg whether its RFQ quotes are withdrawn when it disconnects
        public SessionInfo(final String senderCompIdArg, final String targetCompIdArg, final int firmIdArg,
                final SessionType sessionTypeArg, final Set<Integer> allowedInstrumentIdsArg,
                final boolean cancelOnDisconnectArg, final RfqRole rfqRoleArg,
                final boolean rfqCancelOnDisconnectArg) {
            this(senderCompIdArg, targetCompIdArg, firmIdArg, sessionTypeArg, allowedInstrumentIdsArg,
                    cancelOnDisconnectArg, rfqRoleArg, rfqCancelOnDisconnectArg, SessionProtocol.FIX);
        }

        /// A session as before T-0303: its RFQ quotes are withdrawn when it disconnects.
        ///
        /// @param senderCompIdArg the acceptor CompID
        /// @param targetCompIdArg the client CompID
        /// @param firmIdArg the owning firm
        /// @param sessionTypeArg the session's function
        /// @param allowedInstrumentIdsArg the instruments it may trade; empty = all
        /// @param cancelOnDisconnectArg whether its orders are cancelled on disconnect
        /// @param rfqRoleArg what it may do in RFQ
        public SessionInfo(final String senderCompIdArg, final String targetCompIdArg, final int firmIdArg,
                final SessionType sessionTypeArg, final Set<Integer> allowedInstrumentIdsArg,
                final boolean cancelOnDisconnectArg, final RfqRole rfqRoleArg) {
            this(senderCompIdArg, targetCompIdArg, firmIdArg, sessionTypeArg, allowedInstrumentIdsArg,
                    cancelOnDisconnectArg, rfqRoleArg, true);
        }

        /// A session as before T-0301, with the RFQ role `BOTH`.
        ///
        /// @param senderCompIdArg the acceptor CompID
        /// @param targetCompIdArg the client CompID
        /// @param firmIdArg the owning firm
        /// @param sessionTypeArg the session's function
        /// @param allowedInstrumentIdsArg the instruments it may trade; empty = all
        /// @param cancelOnDisconnectArg whether its orders are cancelled on disconnect
        public SessionInfo(final String senderCompIdArg, final String targetCompIdArg, final int firmIdArg,
                final SessionType sessionTypeArg, final Set<Integer> allowedInstrumentIdsArg,
                final boolean cancelOnDisconnectArg) {
            this(senderCompIdArg, targetCompIdArg, firmIdArg, sessionTypeArg, allowedInstrumentIdsArg,
                    cancelOnDisconnectArg, RfqRole.BOTH);
        }
    }

    /// Classification of FIX session function.
    public enum SessionType {
        /// Order entry session.
        ORDER_ENTRY,
        /// Market data session.
        MARKET_DATA,
        /// Drop copy session.
        DROP_COPY,
        /// RFQ session.
        RFQ
    }
}
