/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.util.Objects;
import java.util.Set;

import org.jspecify.annotations.NullMarked;

/// A FIX session registered with the exchange.
///
/// Sessions are the third section of `MembershipService` (Firm / Session /
/// Account). Each session is keyed by its `targetCompId` (the client-facing
/// CompID) for admin operations; the `senderCompId` + `targetCompId` pair
/// is what QuickFIX/J uses to register the session internally.
///
/// Ingress-validated and runtime-mutable via `MembershipService.addSession`
/// / `updateSession` / `removeSession`.
///
/// **Removal semantics.** Sessions are never physically deleted — the
/// `removed` flag is flipped to `true` so historical state stays in the
/// registry for audit. A removed session rejects new logons; existing
/// connections are logged out by Phase 4.2's live-removal logic. In
/// Phase 4.1 the flag is honoured in the service layer but QFJ picks up
/// removals only on restart.
///
/// @param targetCompId the client CompID (primary admin identity)
/// @param senderCompId the acceptor (server) CompID
/// @param firmId       the firm this session belongs to
/// @param sessionType  classification of the FIX session
/// @param allowedInstrumentIds set of instrument IDs the session may trade;
///                             empty means all allowed
/// @param cancelOnDisconnect `true` if open orders should be cancelled on disconnect
/// @param removed      true once the session has been removed (soft-delete)
/// @param createdAtNanos wall-clock nanos of creation (0 for YAML seed)
/// @param updatedAtNanos wall-clock nanos of the most recent mutation
/// @param rfqRole      what the session may do in RFQ (T-0301, Feature 011 Rule RF-PR);
///                     `null` is read as `BOTH`
/// @param rfqCancelOnDisconnect whether the session's RFQ quotes are withdrawn when it disconnects
///                     (T-0303, Feature 011 Rule DC-2); `true` by default
/// @param protocol     the wire protocol it logs on with (T-0439, Feature 042 Rule SET-1); `null` is
///                     read as `FIX`, so a session stored or broadcast before T-0439 is a FIX session
/// @param gateway      the gateway that serves it (T-0522, ADR 057 section 5): the gateway's producer
///                     id on a matching cluster, from 1; 0 or less (a session stored or broadcast
///                     before T-0522) is read as 1. It never changes for a `SenderCompID`.
@NullMarked
public record Session(
        String targetCompId,
        String senderCompId,
        int firmId,
        SessionType sessionType,
        Set<Integer> allowedInstrumentIds,
        boolean cancelOnDisconnect,
        boolean removed,
        long createdAtNanos,
        long updatedAtNanos,
        RfqRole rfqRole,
        boolean rfqCancelOnDisconnect,
        SessionProtocol protocol,
        int gateway
) {

    /// The session as before T-0522: served by gateway 1.
    ///
    /// @param targetCompIdArg the client CompID
    /// @param senderCompIdArg the acceptor CompID
    /// @param firmIdArg the owning firm
    /// @param sessionTypeArg the session's classification
    /// @param allowedInstrumentIdsArg the instruments it may trade; empty = all
    /// @param cancelOnDisconnectArg whether its orders are cancelled on disconnect
    /// @param removedArg whether it has been removed
    /// @param createdAtNanosArg when it was created
    /// @param updatedAtNanosArg when it was last changed
    /// @param rfqRoleArg what it may do in RFQ
    /// @param rfqCancelOnDisconnectArg whether its RFQ quotes are withdrawn when it disconnects
    /// @param protocolArg the wire protocol it logs on with
    public Session(final String targetCompIdArg, final String senderCompIdArg, final int firmIdArg,
            final SessionType sessionTypeArg, final Set<Integer> allowedInstrumentIdsArg,
            final boolean cancelOnDisconnectArg, final boolean removedArg, final long createdAtNanosArg,
            final long updatedAtNanosArg, final RfqRole rfqRoleArg, final boolean rfqCancelOnDisconnectArg,
            final SessionProtocol protocolArg) {
        this(targetCompIdArg, senderCompIdArg, firmIdArg, sessionTypeArg, allowedInstrumentIdsArg,
                cancelOnDisconnectArg, removedArg, createdAtNanosArg, updatedAtNanosArg, rfqRoleArg,
                rfqCancelOnDisconnectArg, protocolArg, 1);
    }

    /// The session as before T-0439: a FIX session.
    ///
    /// @param targetCompIdArg the client CompID
    /// @param senderCompIdArg the acceptor CompID
    /// @param firmIdArg the owning firm
    /// @param sessionTypeArg the session's classification
    /// @param allowedInstrumentIdsArg the instruments it may trade; empty = all
    /// @param cancelOnDisconnectArg whether its orders are cancelled on disconnect
    /// @param removedArg whether it has been removed
    /// @param createdAtNanosArg when it was created
    /// @param updatedAtNanosArg when it was last changed
    /// @param rfqRoleArg what it may do in RFQ
    /// @param rfqCancelOnDisconnectArg whether its RFQ quotes are withdrawn when it disconnects
    public Session(final String targetCompIdArg, final String senderCompIdArg, final int firmIdArg,
            final SessionType sessionTypeArg, final Set<Integer> allowedInstrumentIdsArg,
            final boolean cancelOnDisconnectArg, final boolean removedArg, final long createdAtNanosArg,
            final long updatedAtNanosArg, final RfqRole rfqRoleArg, final boolean rfqCancelOnDisconnectArg) {
        this(targetCompIdArg, senderCompIdArg, firmIdArg, sessionTypeArg, allowedInstrumentIdsArg,
                cancelOnDisconnectArg, removedArg, createdAtNanosArg, updatedAtNanosArg, rfqRoleArg,
                rfqCancelOnDisconnectArg, SessionProtocol.FIX);
    }

    /// The session as before T-0303: its RFQ quotes are withdrawn when it disconnects.
    ///
    /// @param targetCompIdArg the client CompID
    /// @param senderCompIdArg the acceptor CompID
    /// @param firmIdArg the owning firm
    /// @param sessionTypeArg the session's classification
    /// @param allowedInstrumentIdsArg the instruments it may trade; empty = all
    /// @param cancelOnDisconnectArg whether its orders are cancelled on disconnect
    /// @param removedArg whether it has been removed
    /// @param createdAtNanosArg when it was created
    /// @param updatedAtNanosArg when it was last changed
    /// @param rfqRoleArg what it may do in RFQ
    public Session(final String targetCompIdArg, final String senderCompIdArg, final int firmIdArg,
            final SessionType sessionTypeArg, final Set<Integer> allowedInstrumentIdsArg,
            final boolean cancelOnDisconnectArg, final boolean removedArg, final long createdAtNanosArg,
            final long updatedAtNanosArg, final RfqRole rfqRoleArg) {
        this(targetCompIdArg, senderCompIdArg, firmIdArg, sessionTypeArg, allowedInstrumentIdsArg,
                cancelOnDisconnectArg, removedArg, createdAtNanosArg, updatedAtNanosArg, rfqRoleArg, true);
    }

    /// The session as before T-0301, with the RFQ role `BOTH`.
    ///
    /// @param targetCompIdArg the client CompID
    /// @param senderCompIdArg the acceptor CompID
    /// @param firmIdArg the owning firm
    /// @param sessionTypeArg the session's classification
    /// @param allowedInstrumentIdsArg the instruments it may trade; empty = all
    /// @param cancelOnDisconnectArg whether its orders are cancelled on disconnect
    /// @param removedArg whether it has been removed
    /// @param createdAtNanosArg when it was created
    /// @param updatedAtNanosArg when it was last changed
    public Session(final String targetCompIdArg, final String senderCompIdArg, final int firmIdArg,
            final SessionType sessionTypeArg, final Set<Integer> allowedInstrumentIdsArg,
            final boolean cancelOnDisconnectArg, final boolean removedArg, final long createdAtNanosArg,
            final long updatedAtNanosArg) {
        this(targetCompIdArg, senderCompIdArg, firmIdArg, sessionTypeArg, allowedInstrumentIdsArg,
                cancelOnDisconnectArg, removedArg, createdAtNanosArg, updatedAtNanosArg, RfqRole.BOTH);
    }

    /// Compact constructor validating identity and linkage.
    public Session {
        Objects.requireNonNull(targetCompId, "targetCompId");
        if (targetCompId.isBlank()) {
            throw new IllegalArgumentException("targetCompId must not be blank");
        }
        Objects.requireNonNull(senderCompId, "senderCompId");
        if (senderCompId.isBlank()) {
            throw new IllegalArgumentException("senderCompId must not be blank");
        }
        if (firmId <= 0) {
            throw new IllegalArgumentException("session firmId must be positive: " + firmId);
        }
        Objects.requireNonNull(sessionType, "sessionType");
        // Normalize null allowed-instruments to empty set.
        allowedInstrumentIds = allowedInstrumentIds != null
                ? Set.copyOf(allowedInstrumentIds) : Set.of();
        // T-0301: a session stored or broadcast before the role existed reads as BOTH.
        if (rfqRole == null) {
            rfqRole = RfqRole.BOTH;
        }
        // T-0439: likewise, a session from before the protocol existed is a FIX session.
        if (protocol == null) {
            protocol = SessionProtocol.FIX;
        }
        // T-0522: likewise, a session from before the gateway existed is gateway 1's.
        if (gateway <= 0) {
            gateway = 1;
        }
    }

    /// Returns a copy of this session marked as removed and stamped with the
    /// given timestamp.
    ///
    /// @param timestampNanos wall-clock nanos of the removal event
    /// @return removed copy
    public Session withRemoved(final long timestampNanos) {
        return new Session(targetCompId, senderCompId, firmId, sessionType,
                allowedInstrumentIds, cancelOnDisconnect, true,
                createdAtNanos, timestampNanos, rfqRole, rfqCancelOnDisconnect, protocol, gateway);
    }
}
