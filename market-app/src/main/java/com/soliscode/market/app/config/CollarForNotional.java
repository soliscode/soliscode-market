/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import com.soliscode.market.api.SystemConfigService;
import com.soliscode.market.matching.CollarKeys;
import com.soliscode.market.matching.CollarReference;
import com.soliscode.market.matching.MarketOrderPriceProtection;
import com.soliscode.market.session.MarketOrderCollar;

/// T-0289: the session layer's view of the market-order collar, for a market buy's notional,
/// read live from the collar's settings (`matching.market-order-price-protection`,
/// `matching.market-order-collar.width-bps`, `matching.market-order-collar.reference`), so a
/// runtime change applies to the next order as it does in matching.
final class CollarForNotional implements MarketOrderCollar {

    private final SystemConfigService config;
    private final CollarKeys keys;

    /// Creates the view.
    ///
    /// @param configArg the typed config service holding the collar's settings
    /// @param keysArg   the collar's keys
    CollarForNotional(final SystemConfigService configArg, final CollarKeys keysArg) {
        this.config = configArg;
        this.keys = keysArg;
    }

    @Override
    public int widthBps() {
        if (config.get(keys.priceProtection()) != MarketOrderPriceProtection.COLLAR) {
            return 0;
        }
        return Math.max(0, config.get(keys.widthBps()));
    }

    @Override
    public boolean referenceIsLastTrade() {
        return config.get(keys.reference()) == CollarReference.LAST_TRADE;
    }
}
