/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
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
/// @param rfqRole             what the session may do in RFQ (T-0301); `null` = `BOTH`
/// @param rfqCancelOnDisconnect whether its RFQ quotes are withdrawn when it disconnects (T-0303)
/// @param gateway             the gateway that serves it (T-0522, ADR 057 section 5); 0 or less = 1
public record NewSessionRequest(
        String targetCompId,
        String senderCompId,
        int firmId,
        SessionType sessionType,
        Set<Integer> allowedInstrumentIds,
        boolean cancelOnDisconnect,
        RfqRole rfqRole,
        boolean rfqCancelOnDisconnect,
        int gateway
) {

    /// A request as before T-0522: served by gateway 1.
    ///
    /// @param targetCompIdArg the client CompID
    /// @param senderCompIdArg the acceptor CompID
    /// @param firmIdArg the owning firm
    /// @param sessionTypeArg the session's classification
    /// @param allowedInstrumentIdsArg the instruments it may trade; empty = all
    /// @param cancelOnDisconnectArg whether its orders are cancelled on disconnect
    /// @param rfqRoleArg what it may do in RFQ
    /// @param rfqCancelOnDisconnectArg whether its RFQ quotes are withdrawn when it disconnects
    public NewSessionRequest(final String targetCompIdArg, final String senderCompIdArg, final int firmIdArg,
            final SessionType sessionTypeArg, final Set<Integer> allowedInstrumentIdsArg,
            final boolean cancelOnDisconnectArg, final RfqRole rfqRoleArg, final boolean rfqCancelOnDisconnectArg) {
        this(targetCompIdArg, senderCompIdArg, firmIdArg, sessionTypeArg, allowedInstrumentIdsArg,
                cancelOnDisconnectArg, rfqRoleArg, rfqCancelOnDisconnectArg, 1);
    }

    /// A request as before T-0303: its RFQ quotes are withdrawn when it disconnects.
    ///
    /// @param targetCompIdArg the client CompID
    /// @param senderCompIdArg the acceptor CompID
    /// @param firmIdArg the owning firm
    /// @param sessionTypeArg the session's classification
    /// @param allowedInstrumentIdsArg the instruments it may trade; empty = all
    /// @param cancelOnDisconnectArg whether its orders are cancelled on disconnect
    /// @param rfqRoleArg what it may do in RFQ
    public NewSessionRequest(final String targetCompIdArg, final String senderCompIdArg, final int firmIdArg,
            final SessionType sessionTypeArg, final Set<Integer> allowedInstrumentIdsArg,
            final boolean cancelOnDisconnectArg, final RfqRole rfqRoleArg) {
        this(targetCompIdArg, senderCompIdArg, firmIdArg, sessionTypeArg, allowedInstrumentIdsArg,
                cancelOnDisconnectArg, rfqRoleArg, true);
    }

    /// A request as before T-0301, with the RFQ role `BOTH`.
    ///
    /// @param targetCompIdArg the client CompID
    /// @param senderCompIdArg the acceptor CompID
    /// @param firmIdArg the owning firm
    /// @param sessionTypeArg the session's classification
    /// @param allowedInstrumentIdsArg the instruments it may trade; empty = all
    /// @param cancelOnDisconnectArg whether its orders are cancelled on disconnect
    public NewSessionRequest(final String targetCompIdArg, final String senderCompIdArg, final int firmIdArg,
            final SessionType sessionTypeArg, final Set<Integer> allowedInstrumentIdsArg,
            final boolean cancelOnDisconnectArg) {
        this(targetCompIdArg, senderCompIdArg, firmIdArg, sessionTypeArg, allowedInstrumentIdsArg,
                cancelOnDisconnectArg,
                RfqRole.BOTH);
    }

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
        if (rfqRole == null) {
            rfqRole = RfqRole.BOTH;
        }
        if (gateway <= 0) {
            gateway = 1;
        }
    }
}
