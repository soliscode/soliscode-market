/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.util.Objects;

/// DTO passed to `MembershipService.createFirm(...)`. Validated at ingress;
/// applied as-is on replay.
///
/// @param id         stable integer identity (must be > 0, unique)
/// @param name       human-readable firm name (non-blank)
/// @param smpEnabled firm-level self-match-prevention flag
public record NewFirmRequest(
        int id,
        String name,
        boolean smpEnabled
) {

    /// Compact constructor validating required fields.
    public NewFirmRequest {
        if (id <= 0) {
            throw new IllegalArgumentException("firm id must be positive: " + id);
        }
        Objects.requireNonNull(name, "firm name");
        if (name.isBlank()) {
            throw new IllegalArgumentException("firm name must not be blank");
        }
    }
}
