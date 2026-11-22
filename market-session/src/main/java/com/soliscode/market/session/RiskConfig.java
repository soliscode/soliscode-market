/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

/// Global-level risk limit defaults from `market.risk.*`. Immutable value object
/// passed to `LimitResolver`.
///
/// A value of `-1` means "not configured" (check disabled at global level).
///
/// @param maxNetLongPosition maximum net long position; -1 = disabled
/// @param maxNetShortPosition maximum net short position; -1 = disabled
/// @param maxGrossPosition maximum gross position; -1 = disabled
/// @param maxDailyQty maximum daily cumulative quantity; -1 = disabled
/// @param maxDailyNotional maximum daily cumulative notional; -1 = disabled
/// @param maxOpenExposure maximum open exposure per account; -1 = disabled
/// @param maxFirmOpenExposure maximum open exposure per firm; -1 = disabled
/// @param maxOrderNotional maximum single order notional; -1 = disabled
public record RiskConfig(
        long maxNetLongPosition,
        long maxNetShortPosition,
        long maxGrossPosition,
        long maxDailyQty,
        long maxDailyNotional,
        long maxOpenExposure,
        long maxFirmOpenExposure,
        long maxOrderNotional
) {
    /// A config where all limits are disabled (-1).
    public static final RiskConfig NONE = new RiskConfig(-1, -1, -1, -1, -1, -1, -1, -1);

    /// Returns the configured limit for the given type, or `-1`
    /// if not configured.
    ///
    /// @param type the limit type to query
    /// @return the configured limit value, or `-1`
    public long limitFor(final LimitType type) {
        return switch (type) {
            case MAX_NET_LONG_POSITION  -> maxNetLongPosition;
            case MAX_NET_SHORT_POSITION -> maxNetShortPosition;
            case MAX_GROSS_POSITION     -> maxGrossPosition;
            case MAX_DAILY_QTY          -> maxDailyQty;
            case MAX_DAILY_NOTIONAL     -> maxDailyNotional;
            case MAX_OPEN_EXPOSURE      -> maxOpenExposure;
            case MAX_FIRM_OPEN_EXPOSURE -> maxFirmOpenExposure;
            case MAX_ORDER_NOTIONAL     -> maxOrderNotional;
        };
    }
}
