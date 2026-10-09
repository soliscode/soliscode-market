package com.soliscode.market.rfq;

import com.soliscode.market.api.QuoteWindowStrategy;
import com.soliscode.market.api.VenueClock;

/// Manages quote window lifecycle for all active RFQs.
///
/// Holds the active `QuoteWindowStrategy` (injected at startup).
/// Records timer deadlines as absolute epoch-millisecond timestamps.
/// Fires window-close signals via `RfqTimerCommandPublisher`.
///
/// Thread safety: called from the RFQ consumer thread (openWindow,
/// onQuoteReceived). Timer scheduling is delegated to the timer thread;
/// timer-fire signals arrive on the consumer thread via the inbound transport.
public class QuoteWindowManager {

    /// The venue clock (T-0218).
    private final VenueClock clock;

    private final QuoteWindowStrategy strategy;
    private final RfqTimerCommandPublisher timerPublisher;
    private final long maxTimerSeconds;

    /// Creates a window manager with the given strategy and timer publisher.
    ///
    /// @param strategyArg the quote window strategy
    /// @param timerPublisherArg publisher for scheduling window expiry timers
    /// @param maxTimerSecondsArg maximum allowed window duration in seconds
    public QuoteWindowManager(final QuoteWindowStrategy strategyArg,
                              final RfqTimerCommandPublisher timerPublisherArg,
                              final long maxTimerSecondsArg) {
        this(strategyArg, timerPublisherArg, maxTimerSecondsArg, VenueClock.SYSTEM);
    }

    /// As the constructor without a clock, on the given venue clock (T-0218).
    ///
    /// @param strategyArg see the constructor without a clock
    /// @param timerPublisherArg see the constructor without a clock
    /// @param maxTimerSecondsArg see the constructor without a clock
    /// @param clockArg the venue clock
    public QuoteWindowManager(final QuoteWindowStrategy strategyArg,
                              final RfqTimerCommandPublisher timerPublisherArg,
                              final long maxTimerSecondsArg,
                              final VenueClock clockArg) {
        this.strategy = strategyArg;
        this.timerPublisher = timerPublisherArg;
        this.maxTimerSeconds = maxTimerSecondsArg;
        this.clock = clockArg;
    }

    /// Opens a new window for an RFQ. Returns the absolute deadline epoch ms.
    /// Schedules a timer if the strategy produces a time-based deadline.
    ///
    /// @param rfqId the RFQ identifier
    /// @param instrumentId the instrument identifier
    /// @param requestedExpiry requester-supplied expiry (0 = use strategy default)
    /// @return absolute deadline in epoch milliseconds
    public long openWindow(final long rfqId, final int instrumentId, final long requestedExpiry) {
        long deadline = strategy.onRfqOpened(rfqId, instrumentId, requestedExpiry);

        long maxDeadline = clock.millis() + maxTimerSeconds * 1000;
        if (deadline > maxDeadline) {
            deadline = maxDeadline;
        }

        if (deadline != Long.MAX_VALUE) {
            timerPublisher.scheduleWindowExpiry(rfqId, deadline);
        }
        return deadline;
    }

    /// Called after each quote is received. Returns `true` if the window should
    /// close immediately (e.g. FIRST_RESPONSE or MIN_DEALER threshold met).
    ///
    /// @param rfqId the RFQ identifier
    /// @param tradeableQuoteCount number of tradeable quotes received so far
    /// @return `true` if the window should close now
    public boolean onQuoteReceived(final long rfqId, final int tradeableQuoteCount) {
        return strategy.onQuoteReceived(rfqId, tradeableQuoteCount);
    }
}
