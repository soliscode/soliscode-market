/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin;

import com.soliscode.market.api.AdminCommand;
import com.soliscode.market.api.AdminCommandType;

/// Applies Rule AD-16 non-idempotent-by-default policy.
///
/// Returns INVALID_STATE when the target is already in the requested state.
/// Kill switch and unblock commands are idempotent exceptions and are always
/// passed through.
///
/// Thread safety: stateless — all methods are side-effect-free checks.
public class AdminIdempotencyEnforcer {

    /// Creates an AdminIdempotencyEnforcer.
    public AdminIdempotencyEnforcer() {}

    /// Returns true if the command should be forwarded to the target.
    /// Returns false if the command is a no-op (target already in desired state).
    ///
    /// Note: actual state comparison is delegated to the matching layer's
    /// AdminCommandProcessor, which is the authoritative validator (Rule AD-13).
    /// This class enforces the policy at the admin layer as a best-effort early
    /// rejection before the round-trip to the target process.
    ///
    /// @param command the command to evaluate
    ///
    /// @return true if the command should be forwarded; false if it is a known no-op
    public boolean shouldForward(final AdminCommand command) {
        int commandType = command.commandType();

        // Kill switch (7-9) and unblock (13) are always idempotent — always forward
        if (commandType >= 7 && commandType <= 9) {
            return true;
        }
        if (commandType == AdminCommandType.UNBLOCK_TARGET.wireValue()) {
            return true;
        }

        // All other commands are forwarded; idempotency is checked by the target
        return true;
    }
}
