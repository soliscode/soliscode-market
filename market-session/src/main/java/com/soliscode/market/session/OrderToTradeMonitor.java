package com.soliscode.market.session;

import java.util.Arrays;
import java.util.function.LongSupplier;

import com.soliscode.market.api.RealTime;

/// Per-session rolling-window order-to-trade ratio (OTR) tracker using a pre-allocated circular
/// buffer of second-granularity slots (Feature 027).
///
/// Both `.recordOrder()` and `.recordTrade()` run on the session thread (T1).
/// No synchronization needed.
///
/// Created at session Logon; no per-message allocation on the hot path.
///
/// T-0161: the monitor observes the shared [RateLimitSettings] generation
/// and clears its window the first time it sees a newer one, so a runtime
/// rate-limit reconfiguration (and `TestResetService.resetAll()`) hands the
/// next measurement a clean slate. The window size itself stays fixed at
/// construction (it sizes the preallocated arrays). The legacy
/// `(windowSeconds)` constructor binds a constant generation, so its
/// behaviour is unchanged for unit tests.
public final class OrderToTradeMonitor {

    private final int windowSeconds;
    private final long[] orderSlots;
    private final long[] tradeSlots;
    private final LongSupplier generationFn;
    private int currentSlotIndex;
    private long lastSlotEpochSecond;
    private long seenGeneration;

    /// Creates a monitor with the given rolling window size and no
    /// generation-driven reset (constant generation).
    ///
    /// @param windowSecondsArg rolling window duration in seconds;
    ///        must be at least 1
    public OrderToTradeMonitor(final int windowSecondsArg) {
        this(windowSecondsArg, () -> 0L);
    }

    /// Creates a monitor that clears its window when the supplied
    /// reconfiguration generation advances.
    ///
    /// @param windowSecondsArg rolling window duration in seconds;
    ///        must be at least 1
    /// @param generationFnArg supplies the current reconfig generation
    public OrderToTradeMonitor(final int windowSecondsArg, final LongSupplier generationFnArg) {
        if (windowSecondsArg < 1) {
            throw new IllegalArgumentException("windowSeconds must be >= 1");
        }
        this.windowSeconds = windowSecondsArg;
        this.orderSlots = new long[windowSecondsArg];
        this.tradeSlots = new long[windowSecondsArg];
        this.generationFn = generationFnArg;
        this.lastSlotEpochSecond = RealTime.millis() / 1000L;
        this.currentSlotIndex = 0;
        this.seenGeneration = generationFnArg.getAsLong();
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
    /// Also clears the whole window when the reconfiguration generation has
    /// advanced since this monitor last looked (T-0161).
    private void advanceSlots() {
        long gen = generationFn.getAsLong();
        if (gen != seenGeneration) {
            Arrays.fill(orderSlots, 0L);
            Arrays.fill(tradeSlots, 0L);
            currentSlotIndex = 0;
            lastSlotEpochSecond = RealTime.millis() / 1000L;
            seenGeneration = gen;
            return;
        }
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
