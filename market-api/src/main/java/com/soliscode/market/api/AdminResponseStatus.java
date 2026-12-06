/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Status code returned in AdminResponse. Feature 021.
public enum AdminResponseStatus {
    /// Command executed successfully. Mapped to HTTP 200.
    OK(0),

    /// Unexpected internal error during command processing. Mapped to HTTP 500.
    ERROR(1),

    /// The target is already in the requested state (e.g. halting an already-halted instrument)
    /// or a precondition is not met (e.g. busting an already-busted fill). Mapped to HTTP 409.
    INVALID_STATE(2),

    /// The target entity (instrument, session, participant, fill) does not exist.
    /// Mapped to HTTP 404.
    NOT_FOUND(3),

    /// The downstream process (session layer, sequencer, or matching layer) did not respond
    /// within the configured timeout. Mapped to HTTP 504.
    TIMEOUT(4),

    /// The receiving sequencer is not the active leader in an HA topology.
    /// The caller should retry against the current leader. Mapped to HTTP 503.
    NOT_LEADER(5),

    /// The operator's credentials are missing or invalid. Returned by the admin auth filter
    /// before the command reaches routing. Mapped to HTTP 401.
    UNAUTHORIZED(6),

    /// The command payload is malformed or contains invalid parameters (e.g. missing required
    /// fields, out-of-range values, unknown command type). Mapped to HTTP 400.
    BAD_REQUEST(7),

    /// The per-connection admin command rate limit has been exceeded for state-mutating commands.
    /// The caller should back off and retry. Mapped to HTTP 429.
    RATE_LIMITED(8),

    /// T-0588 (ADR 060, section 4): the command was queued for another process, which applies it;
    /// whether it did shows elsewhere (a gateway's `BREACH_RELEASE` on a matching cluster, queued for
    /// shard 0 and the deciding replica). Mapped to HTTP 202.
    ACCEPTED(9),

    /// T-0588: the command could not be queued for the process that applies it (the gateway's
    /// dispatch refused it); the caller may try again. Mapped to HTTP 503.
    UNAVAILABLE(10);

    private final int wireValue;

    AdminResponseStatus(final int wireValueArg) {
        this.wireValue = wireValueArg;
    }

    /// Returns the SBE wire value for this status.
    ///
    /// @return the wire value
    public int wireValue() {
        return wireValue;
    }
}
