/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.function.ToIntFunction;

import org.jspecify.annotations.Nullable;

/// T-0522 (ADR 057, section 5): which sessions a gateway of a matching cluster serves. Each session
/// is assigned to one gateway in reference data, and a gateway refuses the Logon (or the FIXP
/// Negotiate) of a session assigned to another, with a text that names it. So a session is on one
/// gateway at a time, and its own rules (its exposure, its rate limits, its `ClOrdID` index) are
/// exact.
///
/// Thread safety: immutable; `gatewayOf` must be safe to call from the logon threads.
public final class GatewayAssignment {

    private final int ownGateway;
    private final ToIntFunction<String> gatewayOf;

    /// Creates the assignment of the gateway `ownGatewayArg`.
    ///
    /// @param ownGatewayArg this gateway's number (its producer id)
    /// @param gatewayOfArg the gateway of a client CompID, from reference data (1 when not set; 0 for
    ///        a CompID that reference data does not know, which this check leaves to the others)
    public GatewayAssignment(final int ownGatewayArg, final ToIntFunction<String> gatewayOfArg) {
        this.ownGateway = ownGatewayArg;
        this.gatewayOf = gatewayOfArg;
    }

    /// Why a session may not log on to this gateway, or `null` if it may.
    ///
    /// @param clientCompId the session's client CompID
    /// @return the refusal's text, or `null`
    public @Nullable String refusal(final String clientCompId) {
        int assigned = gatewayOf.applyAsInt(clientCompId);
        if (assigned <= 0 || assigned == ownGateway) {
            return null;
        }
        return "Session " + clientCompId + " is served by gateway " + assigned + ", not by this gateway ("
                + ownGateway + "): log on to gateway " + assigned;
    }

    /// This gateway's number.
    ///
    /// @return the gateway
    public int ownGateway() {
        return ownGateway;
    }
}
