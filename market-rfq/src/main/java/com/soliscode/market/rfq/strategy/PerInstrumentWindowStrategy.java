/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq.strategy;

import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;

import com.soliscode.market.api.EffectiveConfigLookup;
import com.soliscode.market.api.GroupableField;
import com.soliscode.market.api.QuoteWindowStrategy;
import com.soliscode.market.api.RfqWindowType;
import com.soliscode.market.api.VenueClock;

/// Quote-window strategy that resolves the effective RFQ window-type +
/// MIN_DEALER threshold + timer **per instrument** from the Feature 033
/// effective-config resolver (instrument → group → venue), rather than a
/// single venue-wide choice (Feature 039 / T-0161).
///
/// Because [QuoteWindowStrategy#onQuoteReceived] does not carry the
/// instrument id, the per-RFQ resolution is performed in
/// [#onRfqOpened] and remembered by `rfqId`. Only RFQs whose window-type
/// needs quote-count logic (`MIN_DEALER`, `FIRST_RESPONSE`) are remembered;
/// `TIMER` / `REQUESTER_CLOSE` RFQs leave no entry (their `onQuoteReceived`
/// is always "don't close"). The remembered entry is removed when the
/// window closes on a quote, so the map is bounded in steady state (a
/// residual entry can linger only for a MIN_DEALER/FIRST_RESPONSE RFQ that
/// instead times out; T-0271: [#onRfqClosed] lets it go).
///
/// Thread safety: the RFQ consumer thread is the sole caller; the map is a
/// `ConcurrentHashMap` purely for safe publication.
public final class PerInstrumentWindowStrategy implements QuoteWindowStrategy {

    /// The venue clock (T-0218).
    private final VenueClock clock;

    private final EffectiveConfigLookup resolver;
    private final long defaultTimerSeconds;
    private final ConcurrentHashMap<Long, Pending> byRfq = new ConcurrentHashMap<>();

    /// Creates a per-instrument window strategy.
    ///
    /// @param resolverArg the effective-config resolver
    /// @param defaultTimerSecondsArg fallback timer when no per-instrument
    ///        RFQ window duration resolves
    public PerInstrumentWindowStrategy(final EffectiveConfigLookup resolverArg,
                                       final long defaultTimerSecondsArg) {
        this(resolverArg, defaultTimerSecondsArg, VenueClock.SYSTEM);
    }

    /// As the constructor without a clock, on the given venue clock (T-0218).
    ///
    /// @param resolverArg see the constructor without a clock
    /// @param defaultTimerSecondsArg see the constructor without a clock
    /// @param clockArg the venue clock
    public PerInstrumentWindowStrategy(final EffectiveConfigLookup resolverArg,
                                       final long defaultTimerSecondsArg,
                                       final VenueClock clockArg) {
        this.resolver = resolverArg;
        this.defaultTimerSeconds = defaultTimerSecondsArg;
        this.clock = clockArg;
    }

    @Override
    public long onRfqOpened(final long rfqId, final int instrumentId, final long requestedExpiry) {
        RfqWindowType type = resolver.effectiveValue(instrumentId, GroupableField.RFQ_QUOTE_WINDOW_TYPE);
        if (type == null) {
            type = RfqWindowType.TIMER;
        }
        long timerSeconds = effectiveTimerSeconds(instrumentId);

        if (type == RfqWindowType.MIN_DEALER || type == RfqWindowType.FIRST_RESPONSE) {
            int minDealers = 1;
            Integer resolved = resolver.effectiveValue(instrumentId, GroupableField.RFQ_MIN_DEALERS);
            if (resolved != null && resolved > 0) {
                minDealers = resolved;
            }
            byRfq.put(rfqId, new Pending(type, minDealers));
        }

        // T-0303 (Feature 011 Rule W-1): the request's ExpireTime, when it gives one, sets the close
        // whatever the window type; the window manager caps it at max-timer-seconds.
        if (requestedExpiry > 0) {
            return requestedExpiry;
        }
        // T-0303 (Rule W-3): the requester closes the window by acting; the cap is its safety bound.
        if (type == RfqWindowType.REQUESTER_CLOSE) {
            return Long.MAX_VALUE;
        }
        return clock.millis() + timerSeconds * 1000L;
    }

    @Override
    public boolean onQuoteReceived(final long rfqId, final int quoteCount) {
        Pending pending = byRfq.get(rfqId);
        if (pending == null) {
            // TIMER / REQUESTER_CLOSE — quote count never closes the window.
            return false;
        }
        boolean close = switch (pending.type()) {
            case MIN_DEALER     -> quoteCount >= pending.minDealers();
            case FIRST_RESPONSE -> quoteCount >= 1;
            default             -> false;
        };
        if (close) {
            byRfq.remove(rfqId);
        }
        return close;
    }

    @Override
    public void onRfqClosed(final long rfqId) {
        byRfq.remove(rfqId); // T-0271: an RFQ that ended before enough quotes came
    }

    private long effectiveTimerSeconds(final int instrumentId) {
        Duration d = resolver.effectiveValue(instrumentId, GroupableField.RFQ_QUOTE_WINDOW);
        if (d != null && d.toSeconds() > 0) {
            return d.toSeconds();
        }
        return defaultTimerSeconds;
    }

    private record Pending(RfqWindowType type, int minDealers) {}
}
