/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.Locale;

/// Risk limit type discriminator for the five-level precedence chain in `LimitResolver`.
public enum LimitType {
    /// Maximum net long position.
    MAX_NET_LONG_POSITION,
    /// Maximum net short position.
    MAX_NET_SHORT_POSITION,
    /// Maximum gross position.
    MAX_GROSS_POSITION,
    /// Maximum daily cumulative quantity.
    MAX_DAILY_QTY,
    /// Maximum daily cumulative notional.
    MAX_DAILY_NOTIONAL,
    /// Maximum open exposure per account.
    MAX_OPEN_EXPOSURE,
    /// Maximum open exposure per firm.
    MAX_FIRM_OPEN_EXPOSURE,
    /// Maximum single order notional.
    MAX_ORDER_NOTIONAL;

    /// Returns the `ConfigProvider` key for this limit type.
    ///
    /// Maps the enum constant name to a dotted config key, e.g.
    /// `MAX_ORDER_NOTIONAL` becomes `"risk.max-order-notional"`.
    ///
    /// @return the config key string
    public String configKey() {
        return "risk." + name().toLowerCase(Locale.ROOT).replace('_', '-');
    }
}
