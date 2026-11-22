/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

/// The market-order collar as the session layer needs it for a market order's notional (T-0289):
/// its width, and whether its reference is the last trade (falling back to the best opposite
/// price) or the best opposite price only. Matching owns the collar settings; `market-app`
/// adapts them to this view when the collar's settings exist in the process.
///
/// A market buy can fill up to the collar's upper bound, so its notional is counted there. A
/// market sell fills at bids, so its notional is never above the best bid; the collar's lower
/// bound only lowers it, and is not used.
public interface MarketOrderCollar {

    /// No collar: market orders are counted at the best opposite price, else the last trade.
    MarketOrderCollar OFF = new MarketOrderCollar() {
        @Override
        public int widthBps() {
            return 0;
        }

        @Override
        public boolean referenceIsLastTrade() {
            return false;
        }
    };

    /// The collar's width in basis points now: 0 when the collar is off.
    ///
    /// @return the width, 0 or more
    int widthBps();

    /// Whether the collar's reference is the last trade (falling back to the best opposite price)
    /// rather than the best opposite price.
    ///
    /// @return `true` for the last trade first
    boolean referenceIsLastTrade();
}
