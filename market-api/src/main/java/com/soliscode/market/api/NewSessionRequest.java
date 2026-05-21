package com.soliscode.market.api;

import java.util.Objects;
import java.util.Set;

/// DTO passed to `MembershipService.addSession(...)`. Validated at ingress;
/// applied as-is on replay.
///
/// @param targetCompId        the client CompID (non-blank, unique)
/// @param senderCompId        the acceptor CompID (non-blank)
/// @param firmId              the owning firm (must exist)
/// @param sessionType         FIX session classification
/// @param allowedInstrumentIds set of instrument IDs; null / empty = all allowed
/// @param cancelOnDisconnect  cancel-on-disconnect flag
public record NewSessionRequest(
        String targetCompId,
        String senderCompId,
        int firmId,
        SessionType sessionType,
        Set<Integer> allowedInstrumentIds,
        boolean cancelOnDisconnect
) {

    /// Compact constructor validating required fields.
    public NewSessionRequest {
        Objects.requireNonNull(targetCompId, "targetCompId");
        if (targetCompId.isBlank()) {
            throw new IllegalArgumentException("targetCompId must not be blank");
        }
        Objects.requireNonNull(senderCompId, "senderCompId");
        if (senderCompId.isBlank()) {
            throw new IllegalArgumentException("senderCompId must not be blank");
        }
        if (firmId <= 0) {
            throw new IllegalArgumentException("firmId must be positive: " + firmId);
        }
        Objects.requireNonNull(sessionType, "sessionType");
        allowedInstrumentIds = allowedInstrumentIds != null
                ? Set.copyOf(allowedInstrumentIds) : Set.of();
    }
}
