/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import org.jspecify.annotations.Nullable;

/// Partial-update DTO for `MembershipService.updateAccount(accountId, AccountUpdate, ...)`.
///
/// Every field is nullable; null means "leave unchanged." Risk overrides, when
/// present, replace the account's current values (set to 0 to remove an override).
/// Closing an account is done via `closeAccount`, not through this DTO.
///
/// Role requirement: if any risk-override field is non-null, the ingress
/// filter requires `RISK_ADMIN` (or `VENUE_OPERATOR`). Name changes require
/// `FIRM_ADMIN(firmId)` or above.
///
/// @param name                new account name or null to leave unchanged
/// @param maxOrderNotional    new per-order notional cap, or null
/// @param maxOpenExposure     new exposure cap or null
/// @param maxNetLongPosition  new net-long limit or null
/// @param maxNetShortPosition new net short limit or null
/// @param maxGrossPosition    new gross position limit or null
/// @param maxDailyQty         new daily quantity cap or null
/// @param maxDailyNotional    new daily notional cap or null
public record AccountUpdate(
        @Nullable String name,
        @Nullable Long maxOrderNotional,
        @Nullable Long maxOpenExposure,
        @Nullable Long maxNetLongPosition,
        @Nullable Long maxNetShortPosition,
        @Nullable Long maxGrossPosition,
        @Nullable Long maxDailyQty,
        @Nullable Long maxDailyNotional
) {

    /// Returns true if every field is null — i.e. the update is a no-op.
    ///
    /// @return `true` when no field is set and the update would change nothing
    public boolean isEmpty() {
        return name == null
                && maxOrderNotional == null
                && maxOpenExposure == null
                && maxNetLongPosition == null
                && maxNetShortPosition == null
                && maxGrossPosition == null
                && maxDailyQty == null
                && maxDailyNotional == null;
    }

    /// Returns true if any risk-override field is set. Callers use this to
    /// determine whether `RISK_ADMIN` authorization is required in addition
    /// to `FIRM_ADMIN(firmId)`.
    ///
    /// @return `true` when at least one risk-override field is non-null
    public boolean touchesRiskFields() {
        return maxOrderNotional != null
                || maxOpenExposure != null
                || maxNetLongPosition != null
                || maxNetShortPosition != null
                || maxGrossPosition != null
                || maxDailyQty != null
                || maxDailyNotional != null;
    }
}
