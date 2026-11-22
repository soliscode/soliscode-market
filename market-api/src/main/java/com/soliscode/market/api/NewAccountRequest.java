/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.util.Objects;

/// DTO passed to `MembershipService.createAccount(...)`. Validated at ingress;
/// applied as-is on replay. Non-positive risk override values are treated as
/// "no override" at this level — the account falls through to firm/venue.
///
/// @param id                 stable integer identity (must be > 0, unique)
/// @param firmId             owning firm (must exist and not be closed)
/// @param name               FIX Account tag value (tag 1) — non-blank, unique per firm
/// @param maxOrderNotional   per-order notional cap (0 = no override)
/// @param maxOpenExposure    open-order exposure cap (0 = no override)
/// @param maxNetLongPosition net long limit (0 = no override)
/// @param maxNetShortPosition net short limit (0 = no override)
/// @param maxGrossPosition   gross position limit (0 = no override)
/// @param maxDailyQty        daily traded quantity cap (0 = no override)
/// @param maxDailyNotional   daily traded notional cap (0 = no override)
public record NewAccountRequest(
        int id,
        int firmId,
        String name,
        long maxOrderNotional,
        long maxOpenExposure,
        long maxNetLongPosition,
        long maxNetShortPosition,
        long maxGrossPosition,
        long maxDailyQty,
        long maxDailyNotional
) {

    /// Compact constructor validating required fields.
    public NewAccountRequest {
        if (id <= 0) {
            throw new IllegalArgumentException("account id must be positive: " + id);
        }
        if (firmId <= 0) {
            throw new IllegalArgumentException("account firmId must be positive: " + firmId);
        }
        Objects.requireNonNull(name, "account name");
        if (name.isBlank()) {
            throw new IllegalArgumentException("account name must not be blank");
        }
    }

    /// Convenience factory for an account with no risk overrides.
    ///
    /// @param id     stable integer identity
    /// @param firmId owning firm
    /// @param name   FIX Account tag value
    /// @return new request with all overrides zeroed
    public static NewAccountRequest of(final int id, final int firmId, final String name) {
        return new NewAccountRequest(id, firmId, name, 0, 0, 0, 0, 0, 0, 0);
    }
}
