package com.soliscode.market.api;

import java.util.Objects;
import java.util.Set;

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
public record Session(
        String targetCompId,
        String senderCompId,
        int firmId,
        SessionType sessionType,
        Set<Integer> allowedInstrumentIds,
        boolean cancelOnDisconnect,
        boolean removed,
        long createdAtNanos,
        long updatedAtNanos
) {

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
    }

    /// Returns a copy of this session marked as removed and stamped with the
    /// given timestamp.
    ///
    /// @param timestampNanos wall-clock nanos of the removal event
    /// @return removed copy
    public Session withRemoved(final long timestampNanos) {
        return new Session(targetCompId, senderCompId, firmId, sessionType,
                allowedInstrumentIds, cancelOnDisconnect, true,
                createdAtNanos, timestampNanos);
    }
}
