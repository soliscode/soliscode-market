/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.Side;

/// Helper for auction-uncross price computation. MOO/MOC orders carry
/// `price=0` on the wire and rest at `price=0` in the order book; the auction
/// strategy must treat them as having unlimited price aggressiveness so they
/// cross at whatever clearing price the uncross selects.
///
/// See F-035 Rule OT-3 and ADR 018.
///
/// Thread safety: stateless static helper; safe to call from any thread.
final class AuctionPriceUtil {

    private AuctionPriceUtil() {}

    /// Returns the effective limit price for `entry` during auction-uncross
    /// volume computation.
    ///
    /// MOO and MOC orders return `Long.MAX_VALUE` on the buy side and
    /// `Long.MIN_VALUE` on the sell side (unlimited price aggressiveness).
    /// All other order types return their stored limit price unchanged.
    ///
    /// `OrderEntry.price()` is never mutated by this helper — the substitution
    /// is applied only during the strategy's clearing-price sweep. The
    /// resting `OrderEntry.price=0` invariant for MOO/MOC is preserved.
    ///
    /// @param entry the resting order entry under consideration
    /// @param sideWireValue the side wire value (`Side.BUY.wireValue()` or
    ///                      `Side.SELL.wireValue()`)
    /// @return the effective price for clearing-volume computation
    static long effectivePriceFor(final OrderEntry entry, final int sideWireValue) {
        int ot = entry.orderType();
        if (ot == OrderType.MOO.wireValue() || ot == OrderType.MOC.wireValue()) {
            return sideWireValue == Side.BUY.wireValue() ? Long.MAX_VALUE : Long.MIN_VALUE;
        }
        return entry.price();
    }
}
