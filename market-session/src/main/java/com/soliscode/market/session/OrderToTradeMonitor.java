/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.Arrays;

import com.soliscode.market.api.RealTime;

/// Per-session rolling-window order-to-trade ratio (OTR) tracker using a pre-allocated circular
/// buffer of second-granularity slots (Feature 027).
///
/// Both `.recordOrder()` and `.recordTrade()` run on the session thread (T1).
/// No synchronization needed.
///
/// Created at session Logon; no per-message allocation on the hot path.
///
/// T-0375: no runtime change of the rate-limit settings clears the window (Feature 027 Rule
/// RL-19); only a test reset does, through [#clear].
public final class OrderToTradeMonitor {

    private final int windowSeconds;
    private final long[] orderSlots;
    private final long[] tradeSlots;
    private int currentSlotIndex;
    private long lastSlotEpochSecond;

    /// Creates a monitor with the given rolling window size.
    ///
    /// @param windowSecondsArg rolling window duration in seconds;
    ///        must be at least 1
    public OrderToTradeMonitor(final int windowSecondsArg) {
        if (windowSecondsArg < 1) {
            throw new IllegalArgumentException("windowSeconds must be >= 1");
        }
        this.windowSeconds = windowSecondsArg;
        this.orderSlots = new long[windowSecondsArg];
        this.tradeSlots = new long[windowSecondsArg];
        this.lastSlotEpochSecond = RealTime.millis() / 1000L;
        this.currentSlotIndex = 0;
    }

    /// Clears the window (a test reset).
    public void clear() {
        Arrays.fill(orderSlots, 0L);
        Arrays.fill(tradeSlots, 0L);
        currentSlotIndex = 0;
        lastSlotEpochSecond = RealTime.millis() / 1000L;
    }

    /// Called when an order passes all pre-trade checks and is forwarded to the matching layer.
    public void recordOrder() {
        advanceSlots();
        orderSlots[currentSlotIndex]++;
    }

    /// Called from `ExecutionReportBuilder` on ExecType=Fill or PartialFill.
    public void recordTrade() {
        advanceSlots();
        tradeSlots[currentSlotIndex]++;
    }

    /// Returns the current order-to-trade ratio over the rolling
    /// window. Returns `Double.POSITIVE_INFINITY` when trade count
    /// is zero (no fills yet).
    ///
    /// @return the order-to-trade ratio
    public double currentRatio() {
        advanceSlots();
        long totalOrders = 0;
        long totalTrades = 0;
        for (int i = 0; i < windowSeconds; i++) {
            totalOrders += orderSlots[i];
            totalTrades += tradeSlots[i];
        }
        if (totalTrades == 0) {
            return totalOrders == 0 ? 0.0 : Double.POSITIVE_INFINITY;
        }
        return (double) totalOrders / totalTrades;
    }

    /// Advances the circular buffer to the current second, zeroing expired slots.
    private void advanceSlots() {
        long nowSecond = RealTime.millis() / 1000L;
        long delta = nowSecond - lastSlotEpochSecond;
        if (delta <= 0) {
            return;
        }

        long slotsToAdvance = Math.min(delta, windowSeconds);
        for (long i = 0; i < slotsToAdvance; i++) {
            currentSlotIndex = (currentSlotIndex + 1) % windowSeconds;
            orderSlots[currentSlotIndex] = 0;
            tradeSlots[currentSlotIndex] = 0;
        }
        lastSlotEpochSecond = nowSecond;
    }
}
