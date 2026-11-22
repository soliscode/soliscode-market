/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.CircuitBreakerReference;

/// Evaluates fill prices against the circuit breaker band after each sweep. Feature 016.
///
/// Thread safety: NOT thread-safe. Single-threaded access from the matching thread only.
public final class CircuitBreakerMonitor {

    private static final Logger LOG = LoggerFactory.getLogger(CircuitBreakerMonitor.class);

    private final int instrumentId;
    private final int bandWidthBps;
    @SuppressWarnings("UnusedVariable") // reserved for reference-price selection
    private final CircuitBreakerReference reference;
    private final int cooldownSeconds;
    private final int dailyCap;

    private boolean triggered;
    private long cooldownUntilNanos;
    private int dailyTriggerCount;

    /// Creates a circuit breaker monitor for one instrument.
    ///
    /// @param instrumentIdArg the instrument this monitor guards
    /// @param bandWidthBpsArg circuit breaker band width in basis points
    /// @param referenceArg price reference for the band (LAST_TRADE, BEST_BID, BEST_ASK)
    /// @param cooldownSecondsArg seconds before the circuit breaker auto-clears; 0 = manual reset only
    /// @param dailyCapArg maximum number of circuit breaker trips per day; 0 = no cap
    public CircuitBreakerMonitor(final int instrumentIdArg, final int bandWidthBpsArg,
                                  final CircuitBreakerReference referenceArg,
                                  final int cooldownSecondsArg, final int dailyCapArg) {
        this.instrumentId = instrumentIdArg;
        this.bandWidthBps = bandWidthBpsArg;
        this.reference = referenceArg;
        this.cooldownSeconds = cooldownSecondsArg;
        this.dailyCap = dailyCapArg;
    }

    /// Checks whether a fill price breaches the band. Called after each sweep.
    ///
    /// @param fillPrice the fill price (fixed-point x 10,000)
    /// @param referencePrice the appropriate reference price (0 if unavailable)
    /// @param nowNanos current monotonic time in nanoseconds
    ///
    /// @return `true` if the circuit breaker was triggered
    public boolean checkFill(final long fillPrice, final long referencePrice, final long nowNanos) {
        // Clear stale trigger if cooldown has elapsed
        if (triggered && cooldownSeconds > 0
                && nowNanos >= cooldownUntilNanos) {
            triggered = false;
            LOG.info("Circuit breaker cooldown elapsed for instrument {}", instrumentId);
        }

        if (referencePrice <= 0) {
            return false;
        }

        // T-0290: bounded, so a large price cannot overflow (ADR 046 §2).
        long band = bandWidthBps > 0 && referencePrice > Long.MAX_VALUE / bandWidthBps
                ? Long.MAX_VALUE / 2 : (referencePrice * bandWidthBps) / 10_000L;
        long upper = referencePrice + band;
        long lower = referencePrice - band;

        if (fillPrice > upper || fillPrice < lower) {
            if (dailyCap > 0 && dailyTriggerCount >= dailyCap) {
                LOG.warn("Circuit breaker daily cap reached for instrument {}, ignoring breach", instrumentId);
                return false;
            }
            triggered = true;
            dailyTriggerCount++;
            if (cooldownSeconds > 0) {
                cooldownUntilNanos = nowNanos + (long) cooldownSeconds * 1_000_000_000L;
            }
            LOG.warn("Circuit breaker triggered for instrument {}: fillPx={} ref={} band=[{},{}]",
                    instrumentId, fillPrice, referencePrice, lower, upper);
            return true;
        }
        return false;
    }

    /// Returns whether the circuit breaker is currently triggered.
    ///
    /// @return `true` if the circuit breaker is active
    public boolean isTriggered() { return triggered; }

    /// Manually clears the circuit breaker (admin reset).
    public void reset() {
        triggered = false;
        cooldownUntilNanos = 0;
    }

    /// T-0210: writes the breaker's state to a venue snapshot.
    ///
    /// @param out the snapshot
    void writeSnapshot(final SnapshotBuffer out) {
        out.putBoolean(triggered).putTime(cooldownUntilNanos).putInt(dailyTriggerCount);
    }

    /// T-0210: restores the section written by [#writeSnapshot].
    ///
    /// @param in the snapshot
    void restoreSnapshot(final SnapshotBuffer in) {
        triggered = in.getBoolean();
        cooldownUntilNanos = in.getLong();
        dailyTriggerCount = in.getInt();
    }

    /// Resets the daily trigger count; called at day start.
    public void resetDailyCount() {
        dailyTriggerCount = 0;
    }
}
