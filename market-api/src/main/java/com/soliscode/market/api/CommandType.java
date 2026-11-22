/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Discriminator for MatchingCommand subtypes. The SBE schema field at byte offset 0 is named
/// `commandType`; the SBE message envelope uses `templateId` as the schema-level
/// message discriminator. Within the message payload the byte-0 discriminator field is
/// `commandType`.
public enum CommandType {
    /// Submit a new order.
    NEW_ORDER(1),
    /// Cancel an existing order.
    CANCEL(2),
    /// Cancel and replace an existing order with new parameters.
    CANCEL_REPLACE(3),
    /// Cancel all orders for a session or instrument.
    CANCEL_ALL(4),
    /// Instrument state transition (Feature 016).
    STATE_TRANSITION(5),
    /// Kill switch: cancel all orders and block entry for a session (Feature 020).
    KILL_SWITCH_SESSION(6),
    /// Kill switch: cancel all orders and block entry for a firm (Feature 020).
    KILL_SWITCH_FIRM(7),
    /// Kill switch: cancel all orders and block entry for an account (Feature 020).
    KILL_SWITCH_ACCOUNT(8),
    /// End-of-day cut marker (Feature 029).
    EOD_CUT(9),
    /// Test-only: reset all state to initial, gated by config.
    RESET(10),
    /// Cancel all DAY orders across all sessions (Feature 029).
    CANCEL_ALL_DAY(11),
    /// Kill-switch release (T-0190): the unblock of a session / firm / account kill switch,
    /// sequenced so the release is in the command log and acknowledged on the event log.
    /// `quantity` carries the `KillSwitchScope` wire value; the target id is in the field
    /// matching the scope (`sessionId`, `firmId` or `accountId`).
    KILL_SWITCH_RELEASE(12);

    private final int wireValue;

    CommandType(final int wireValueArg) {
        this.wireValue = wireValueArg;
    }

    /// Returns the SBE wire value for this command type.
    ///
    /// @return the wire value
    public int wireValue() {
        return wireValue;
    }
}
