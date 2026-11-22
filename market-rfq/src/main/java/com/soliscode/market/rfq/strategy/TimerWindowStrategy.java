/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq.strategy;

import java.time.Duration;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.EffectiveConfigLookup;
import com.soliscode.market.api.GroupableField;
import com.soliscode.market.api.QuoteWindowStrategy;
import com.soliscode.market.api.VenueClock;

/// Closes the window after a configured duration.
///
/// The deadline is set in `onRfqOpened()` and the timer fires via the
/// timer thread -> RfqTimerCommandPublisher -> sequencer -> consumer thread.
///
/// **Per-instrument override (Feature 033).** When constructed with an
/// `EffectiveConfigLookup`, the timer duration is resolved
/// per-instrument from `GroupableField.RFQ_QUOTE_WINDOW`, walking the
/// three-tier (instrument → group → venue) chain. If no override exists
/// at any tier, the resolver returns the venue-default Duration which
/// equals the static `timerSeconds` originally supplied at construction.
/// When constructed without a resolver, behavior is the legacy static
/// `timerSeconds`.
///
/// Thread safety: NOT thread-safe. Called from the RFQ consumer thread only.
public class TimerWindowStrategy implements QuoteWindowStrategy {

    /// The venue clock (T-0218).
    private final VenueClock clock;

    private final long timerSeconds;
    private final @Nullable EffectiveConfigLookup resolver;

    /// Creates a timer window strategy with the given static duration
    /// (legacy / test wiring; no per-instrument resolution).
    ///
    /// @param timerSecondsArg window duration in seconds
    public TimerWindowStrategy(final long timerSecondsArg) {
        this(timerSecondsArg, null);
    }

    /// Creates a timer window strategy with a static fallback duration and
    /// a per-instrument config resolver. The resolver wins when it produces
    /// a non-null, non-zero value for `RFQ_QUOTE_WINDOW`; otherwise the
    /// static `timerSeconds` is used.
    ///
    /// @param timerSecondsArg   fallback window duration in seconds
    /// @param resolverArg       resolver for per-instrument overrides, or null
    public TimerWindowStrategy(final long timerSecondsArg,
                               final @Nullable EffectiveConfigLookup resolverArg) {
        this(timerSecondsArg, resolverArg, VenueClock.SYSTEM);
    }

    /// As the constructor without a clock, on the given venue clock (T-0218).
    ///
    /// @param timerSecondsArg see the constructor without a clock
    /// @param resolverArg see the constructor without a clock
    /// @param clockArg the venue clock
    public TimerWindowStrategy(final long timerSecondsArg,
                               final @Nullable EffectiveConfigLookup resolverArg,
                               final VenueClock clockArg) {
        this.timerSeconds = timerSecondsArg;
        this.resolver = resolverArg;
        this.clock = clockArg;
    }

    @Override
    public long onRfqOpened(final long rfqId, final int instrumentId, final long requestedExpiry) {
        if (requestedExpiry > 0) {
            return requestedExpiry; // requester-supplied; will be capped by QuoteWindowManager
        }
        long seconds = effectiveTimerSeconds(instrumentId);
        return clock.millis() + seconds * 1000;
    }

    @Override
    public boolean onQuoteReceived(final long rfqId, final int quoteCount) {
        return false; // timer only -- never closes early on quote receipt
    }

    private long effectiveTimerSeconds(final int instrumentId) {
        if (resolver != null) {
            try {
                Duration d = resolver.effectiveValue(instrumentId, GroupableField.RFQ_QUOTE_WINDOW);
                if (d != null) {
                    long s = d.toSeconds();
                    if (s > 0) {
                        return s;
                    }
                }
            } catch (final RuntimeException ignored) {
                // Defensive: any resolver failure (e.g., unknown instrument
                // during cold-path miss) falls back to the static default.
            }
        }
        return timerSeconds;
    }
}
