/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import org.jspecify.annotations.Nullable;

/// The target kind of a kill switch, block or unblock (T-0193).
///
/// `BLOCK_TARGET` / `UNBLOCK_TARGET` admin commands carry the scope in [AdminCommand#parameter] as
/// [#wireValue], and the target id in the field that matches the scope: [AdminCommand#sessionId],
/// [AdminCommand#firmId] or [AdminCommand#accountId].
public enum KillSwitchScope {
    /// One FIX session, identified by its integer session id.
    SESSION,
    /// Every session of one firm.
    FIRM,
    /// One account.
    ACCOUNT;

    /// Stable wire encoding. `0` is reserved for "not set".
    ///
    /// @return wire value in `[1, 3]`
    public int wireValue() {
        return switch (this) {
            case SESSION -> 1;
            case FIRM    -> 2;
            case ACCOUNT -> 3;
        };
    }

    /// Inverse of [#wireValue].
    ///
    /// @param wire wire value previously produced by [#wireValue]
    /// @return the matching scope, or `null` if unrecognised
    public static @Nullable KillSwitchScope fromWireValue(final long wire) {
        if (wire == 1) {
            return SESSION;
        } else if (wire == 2) {
            return FIRM;
        } else if (wire == 3) {
            return ACCOUNT;
        }
        return null;
    }

    /// Returns the target id `command` carries for this scope.
    ///
    /// @param command a block, unblock or kill-switch command
    /// @return the session, firm or account id
    public int targetId(final AdminCommand command) {
        return switch (this) {
            case SESSION -> command.sessionId();
            case FIRM    -> command.firmId();
            case ACCOUNT -> command.accountId();
        };
    }

    /// Returns the scope of a `KILL_SWITCH_*` command type.
    ///
    /// @param commandType an [AdminCommandType] wire value
    /// @return the scope, or `null` if `commandType` is not a kill switch
    public static @Nullable KillSwitchScope ofKillSwitch(final int commandType) {
        if (commandType == AdminCommandType.KILL_SWITCH_SESSION.wireValue()) {
            return SESSION;
        } else if (commandType == AdminCommandType.KILL_SWITCH_FIRM.wireValue()) {
            return FIRM;
        } else if (commandType == AdminCommandType.KILL_SWITCH_ACCOUNT.wireValue()) {
            return ACCOUNT;
        }
        return null;
    }
}
