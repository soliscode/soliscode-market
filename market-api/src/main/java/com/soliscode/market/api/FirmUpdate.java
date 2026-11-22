/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import org.jspecify.annotations.Nullable;

/// Partial-update DTO for `MembershipService.updateFirm(firmId, FirmUpdate, ...)`.
///
/// Every field is nullable; null means "leave unchanged." Suspension is
/// mutated through dedicated `suspendFirm` / `resumeFirm` commands, not through
/// this DTO — including a `suspended` field here would collide with those
/// audit-trail-distinct operations.
///
/// @param name       new firm name, or null to leave unchanged
/// @param smpEnabled new SMP flag, or null to leave unchanged
public record FirmUpdate(
        @Nullable String name,
        @Nullable Boolean smpEnabled
) {

    /// Returns true if every field is null — i.e. the update is a no-op.
    ///
    /// @return `true` when no field is set and the update would change nothing
    public boolean isEmpty() {
        return name == null && smpEnabled == null;
    }
}
