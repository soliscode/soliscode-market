/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import com.soliscode.market.api.Notional;

/// Tracks daily cumulative filled quantity and notional for a single
/// (accountId/firmId, instrumentId) pair. Reset at market open.
///
/// Thread safety: all public methods are synchronized on the record instance.
public final class DailyVolumeRecord {

    private long dailyCumQty;
    private long dailyCumNotional;

    /// Creates a zero-initialized daily volume record.
    public DailyVolumeRecord() {
        this(0L, 0L);
    }

    /// Creates a daily volume record with the given initial values.
    ///
    /// @param dailyCumQtyArg initial cumulative filled quantity
    /// @param dailyCumNotionalArg initial cumulative filled notional
    public DailyVolumeRecord(final long dailyCumQtyArg, final long dailyCumNotionalArg) {
        this.dailyCumQty = dailyCumQtyArg;
        this.dailyCumNotional = dailyCumNotionalArg;
    }

    /// Adds a fill to the daily volume.
    ///
    /// @param fillQty the filled quantity to add
    /// @param fillNotional the filled notional value to add
    public synchronized void addFill(final long fillQty, final long fillNotional) {
        dailyCumQty = Notional.add(dailyCumQty, fillQty);
        dailyCumNotional = Notional.add(dailyCumNotional, fillNotional);
    }

    /// Resets to zero (market open or admin reset).
    public synchronized void reset() {
        dailyCumQty = 0;
        dailyCumNotional = 0;
    }

    /// Returns the cumulative filled quantity for the day.
    ///
    /// @return cumulative quantity
    public synchronized long dailyCumQty() { return dailyCumQty; }

    /// Returns the cumulative filled notional for the day.
    ///
    /// @return cumulative notional
    public synchronized long dailyCumNotional() { return dailyCumNotional; }

    /// Checks whether adding the given order would breach daily volume limits.
    ///
    /// @param orderQty quantity of the proposed order
    /// @param orderNotional notional value of the proposed order (price * qty)
    /// @param maxDailyQty maximum daily quantity; -1 = no limit
    /// @param maxDailyNotional maximum daily notional; -1 = no limit
    ///
    /// @return `true` if within limits; `false` if breached
    public synchronized boolean checkLimits(final long orderQty, final long orderNotional,
                                            final long maxDailyQty, final long maxDailyNotional) {
        if (maxDailyQty > 0 && Notional.add(dailyCumQty, orderQty) > maxDailyQty) {
            return false;
        }
        if (maxDailyNotional > 0 && Notional.add(dailyCumNotional, orderNotional) > maxDailyNotional) {
            return false;
        }
        return true;
    }
}
