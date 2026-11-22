/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import com.soliscode.market.api.Notional;

/// Tracks cumulative filled quantity for a single
/// (accountId/firmId, instrumentId) pair.
///
/// All reads and writes are protected by `synchronized (this)` to
/// support cross-session access for firm-level aggregation.
///
/// Thread safety: all public methods are synchronized on the record
/// instance.
public final class PositionRecord {

    private long longQty;
    private long shortQty;

    /// Creates a position record with zero long and short quantities.
    public PositionRecord() {
        this(0L, 0L);
    }

    /// Creates a position record with the given initial quantities.
    ///
    /// @param longQtyArg initial long (buy-side) quantity
    /// @param shortQtyArg initial short (sell-side) quantity
    public PositionRecord(final long longQtyArg, final long shortQtyArg) {
        this.longQty = longQtyArg;
        this.shortQty = shortQtyArg;
    }

    /// Adds a fill to the appropriate side.
    ///
    /// @param side 0=Buy, 1=Sell
    /// @param fillQty the filled quantity
    public synchronized void addFill(final int side, final long fillQty) {
        // Buy
        if (side == 0) {
            longQty += fillQty;
        // Sell
        } else {
            shortQty += fillQty;
        }
    }

    /// Resets to the given values (admin reset command).
    ///
    /// @param newLongQty the new long quantity
    /// @param newShortQty the new short quantity
    public synchronized void reset(final long newLongQty, final long newShortQty) {
        this.longQty = newLongQty;
        this.shortQty = newShortQty;
    }

    /// Returns the cumulative long (buy-side) quantity.
    /// @return the long quantity
    public synchronized long longQty() { return longQty; }
    /// Returns the cumulative short (sell-side) quantity.
    /// @return the short quantity
    public synchronized long shortQty() { return shortQty; }

    /// Net position: longQty - shortQty. Positive = net long;
    /// negative = net short.
    ///
    /// @return the net position
    public synchronized long netQty() { return longQty - shortQty; }

    /// Gross position: longQty + shortQty.
    ///
    /// @return the gross position
    public synchronized long grossQty() { return longQty + shortQty; }

    /// Checks whether adding the given order would breach position
    /// limits.
    ///
    /// @param side 0=Buy, 1=Sell
    /// @param orderQty quantity of the proposed order
    /// @param maxNetLong maximum net long position; -1 = no limit
    /// @param maxNetShort maximum net short position; -1 = no limit
    /// @param maxGross maximum gross position; -1 = no limit
    /// @return `true` if within limits; `false` if breached
    public synchronized boolean checkLimits(final int side, final long orderQty,
            final long maxNetLong, final long maxNetShort, final long maxGross) {
        return checkLimits(side, orderQty, 0L, 0L, maxNetLong, maxNetShort, maxGross);
    }

    /// T-0308: as [#checkLimits(int, long, long, long, long)], with quantities not yet counted here
    /// added first (RFQ trades in flight, [RfqTradesInFlight]).
    ///
    /// @param side 0=Buy, 1=Sell
    /// @param orderQty the quantity proposed
    /// @param extraLong a quantity bought not yet counted
    /// @param extraShort a quantity sold not yet counted
    /// @param maxNetLong maximum net long; 0 or less for none
    /// @param maxNetShort maximum net short; 0 or less for none
    /// @param maxGross maximum gross; 0 or less for none
    /// @return `true` if within limits
    public synchronized boolean checkLimits(final int side, final long orderQty, final long extraLong,
            final long extraShort, final long maxNetLong, final long maxNetShort, final long maxGross) {
        long projectedLong = Notional.add(longQty, extraLong);
        long projectedShort = Notional.add(shortQty, extraShort);
        if (side == 0) {
            projectedLong = Notional.add(projectedLong, orderQty);
        } else {
            projectedShort = Notional.add(projectedShort, orderQty);
        }

        long projectedNet = projectedLong - projectedShort;
        long projectedGross = projectedLong + projectedShort;

        if (maxNetLong > 0 && projectedNet > maxNetLong) {
            return false;
        }
        if (maxNetShort > 0 && -projectedNet > maxNetShort) {
            return false;
        }
        if (maxGross > 0 && projectedGross > maxGross) {
            return false;
        }
        return true;
    }
}
