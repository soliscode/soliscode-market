/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.QuoteWindowStrategy;
import com.soliscode.market.api.RfqWindowType;

/// Works out when an RFQ's quote window closes, and whether a quote closes it early.
///
/// ADR 065 (T-0310): the window is decided from the facts the RFQ opened under (its window type,
/// duration and minimum dealers, carried in its QuoteRequest entry) and the command's logged time
/// (`nowMs`); the manager reads no clock and schedules nothing: the engine arms the deadline it returns,
/// so that a replay sets the same deadline and arms none. The strategy logic of the window types (TIMER,
/// MIN_DEALER, FIRST_RESPONSE, REQUESTER_CLOSE) is applied here from the type the RFQ holds.
///
/// A manager made with a [QuoteWindowStrategy] (a processor driven without an entry's facts, in tests)
/// asks the strategy instead, for an RFQ that holds no window type, and arms the window itself.
///
/// Thread safety: called from the RFQ consumer thread only.
public class QuoteWindowManager {

    private final @Nullable QuoteWindowStrategy fallback;
    private final @Nullable RfqTimerCommandPublisher timerPublisher;
    private long maxTimerSeconds;
    /// T-0361: the shortest window a requested expiry may give; 0, none.
    private long minTimerSeconds;

    /// ADR 065: a window manager deciding from the RFQ's own facts.
    ///
    /// @param maxTimerSecondsArg maximum allowed window duration in seconds
    public QuoteWindowManager(final long maxTimerSecondsArg) {
        this.fallback = null;
        this.timerPublisher = null;
        this.maxTimerSeconds = maxTimerSecondsArg;
    }

    /// A window manager asking `strategyArg` for an RFQ that holds no window type, and arming its
    /// window on `timerPublisherArg`.
    ///
    /// @param strategyArg the quote window strategy
    /// @param timerPublisherArg publisher for scheduling window expiry timers
    /// @param maxTimerSecondsArg maximum allowed window duration in seconds
    public QuoteWindowManager(final QuoteWindowStrategy strategyArg,
                              final RfqTimerCommandPublisher timerPublisherArg,
                              final long maxTimerSecondsArg) {
        this.fallback = strategyArg;
        this.timerPublisher = timerPublisherArg;
        this.maxTimerSeconds = maxTimerSecondsArg;
    }

    /// Opens the quote window of an RFQ holding no window type (the strategy decides), at `nowMs`.
    ///
    /// @param rfqId the RFQ
    /// @param instrumentId the instrument
    /// @param requestedExpiry the request's ExpireTime, or 0
    /// @param nowMs the command's logged time, epoch ms
    /// @return the deadline, epoch ms
    public long openWindow(final long rfqId, final int instrumentId, final long requestedExpiry, final long nowMs) {
        return openWindow(rfqId, instrumentId, null, 0L, requestedExpiry, nowMs);
    }

    /// Opens the quote window: its close, from the request's ExpireTime when it gives one (raised to the
    /// minimum, T-0361), else from the window type and duration, capped at `max-timer-seconds` from `nowMs`.
    ///
    /// @param rfqId the RFQ
    /// @param instrumentId the instrument
    /// @param type the RFQ's window type, or `null` to ask the strategy
    /// @param durationMs the window's duration, ms (0 or less: up to the cap)
    /// @param requestedExpiry the request's ExpireTime, or 0
    /// @param nowMs the command's logged time, epoch ms
    /// @return the deadline, epoch ms
    public long openWindow(final long rfqId, final int instrumentId, final @Nullable RfqWindowType type,
                           final long durationMs, final long requestedExpiry, final long nowMs) {
        // T-0361 (Rule W-1): a requested expiry closer than the minimum is raised to it.
        long expiry = requestedExpiry > 0 ? Math.max(requestedExpiry, nowMs + minTimerSeconds * 1000)
            : requestedExpiry;
        QuoteWindowStrategy strategy = fallback;
        long deadline;
        if (type == null && strategy != null) {
            deadline = strategy.onRfqOpened(rfqId, instrumentId, expiry);
        } else if (expiry > 0) {
            deadline = expiry; // T-0303 (Rule W-1): the request's ExpireTime, whatever the type
        } else if (type == RfqWindowType.REQUESTER_CLOSE || durationMs <= 0) {
            deadline = Long.MAX_VALUE; // Rule W-3: the cap is its safety bound
        } else {
            deadline = nowMs + durationMs;
        }
        long maxDeadline = nowMs + maxTimerSeconds * 1000;
        if (deadline > maxDeadline) {
            deadline = maxDeadline;
        }
        RfqTimerCommandPublisher timers = timerPublisher;
        if (timers != null && deadline != Long.MAX_VALUE) {
            timers.scheduleWindowExpiry(rfqId, deadline);
        }
        return deadline;
    }

    /// T-0361 (Feature 011 Rule W-1): sets the shortest window a request's ExpireTime may give.
    ///
    /// @param seconds the minimum, 0 or more
    public void setMinTimerSeconds(final long seconds) {
        this.minTimerSeconds = Math.max(0L, seconds);
    }

    /// ADR 065: sets the window's maximum and the cap on a request's ExpireTime, for the run.
    ///
    /// @param seconds the maximum
    public void setMaxTimerSeconds(final long seconds) {
        this.maxTimerSeconds = seconds;
    }

    /// ADR 066 (T-0614): the window's maximum, seconds, for the engine's snapshot.
    ///
    /// @return the maximum
    long maxTimerSeconds() {
        return maxTimerSeconds;
    }

    /// ADR 066: the window's minimum, seconds, for the engine's snapshot.
    ///
    /// @return the minimum
    long minTimerSeconds() {
        return minTimerSeconds;
    }

    /// Whether a quote closes the window early, for an RFQ holding no window type (the strategy decides).
    ///
    /// @param rfqId the RFQ
    /// @param tradeableQuoteCount the tradeable quotes it holds
    /// @return `true` if the window closes now
    public boolean onQuoteReceived(final long rfqId, final int tradeableQuoteCount) {
        return onQuoteReceived(rfqId, null, 1, tradeableQuoteCount);
    }

    /// Whether a quote closes the window early: under MIN_DEALER once it holds `minDealers` tradeable
    /// quotes, under FIRST_RESPONSE at the first; never under TIMER or REQUESTER_CLOSE.
    ///
    /// @param rfqId the RFQ
    /// @param type the RFQ's window type, or `null` to ask the strategy
    /// @param minDealers the quotes a MIN_DEALER window waits for
    /// @param tradeableQuoteCount the tradeable quotes it holds
    /// @return `true` if the window closes now
    public boolean onQuoteReceived(final long rfqId, final @Nullable RfqWindowType type, final int minDealers,
                                   final int tradeableQuoteCount) {
        QuoteWindowStrategy strategy = fallback;
        if (type == null) {
            return strategy != null && strategy.onQuoteReceived(rfqId, tradeableQuoteCount);
        }
        return switch (type) {
            case MIN_DEALER -> tradeableQuoteCount >= Math.max(1, minDealers);
            case FIRST_RESPONSE -> tradeableQuoteCount >= 1;
            default -> false;
        };
    }

    /// T-0271: the RFQ has ended; a strategy keeping per-RFQ state forgets it.
    ///
    /// @param rfqId the RFQ
    public void onRfqClosed(final long rfqId) {
        QuoteWindowStrategy strategy = fallback;
        if (strategy != null) {
            strategy.onRfqClosed(rfqId);
        }
    }
}
