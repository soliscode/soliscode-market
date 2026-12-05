/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntPredicate;
import java.util.function.LongSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.PublishedTotals;

/// T-0584 (ADR 058, sections 4 and 5) — what the pre-trade checks need of a gateway's copy of the
/// other gateways' published totals: the copy itself, its largest allowed age, and what a stale copy
/// does.
///
/// Thread safety: read by the order-entry threads; the counters and the state are atomics.
public final class PublishedTotalsGuard {

    /// What a gateway does with an order when its copy is older than the bound.
    public enum WhenStale {
        /// An order that adds exposure, to which a firm-wide or account rule with a limit applies, is
        /// rejected.
        REJECT,
        /// The order is checked against the copy as it is.
        CONTINUE
    }

    /// The text of a rejection for a stale copy.
    public static final String STALE_TEXT = "Firm-wide totals are older than the bound";

    private static final Logger LOG = LoggerFactory.getLogger(PublishedTotalsGuard.class);

    private final PublishedTotals copy;
    private final long maxAgeNanos;
    private final WhenStale whenStale;
    private final IntPredicate firmOnOtherGateways;
    private final LongSupplier clock;
    private final AtomicLong rejected = new AtomicLong();
    private final AtomicBoolean stale = new AtomicBoolean();

    /// Creates the guard.
    ///
    /// @param copyArg the gateway's copy
    /// @param maxAgeNanosArg the largest allowed age (`market.session.firm-totals.max-age`)
    /// @param whenStaleArg what a stale copy does (`market.session.firm-totals.when-stale`)
    /// @param firmOnOtherGatewaysArg whether a firm has a session assigned to another gateway
    /// @param clockArg the monotonic clock (`System::nanoTime`)
    public PublishedTotalsGuard(final PublishedTotals copyArg, final long maxAgeNanosArg,
            final WhenStale whenStaleArg, final IntPredicate firmOnOtherGatewaysArg, final LongSupplier clockArg) {
        this.copy = copyArg;
        this.maxAgeNanos = maxAgeNanosArg;
        this.whenStale = whenStaleArg;
        this.firmOnOtherGateways = firmOnOtherGatewaysArg;
        this.clock = clockArg;
    }

    /// The copy that the checks add to their own counts.
    ///
    /// @return the copy
    public PublishedTotals copy() {
        return copy;
    }

    /// Whether, now, an order that adds exposure is rejected for a stale copy when a rule with a
    /// limit applies to it.
    ///
    /// @return `true` if the copy is older than the bound and the setting is [WhenStale#REJECT]
    public boolean rejectsNow() {
        return refresh() && whenStale == WhenStale.REJECT;
    }

    /// Takes the copy's age now and notes the change between fresh and stale, with one log line. The
    /// gateway's totals thread calls it at each tick, so that the state and the log line follow the age
    /// with no order; a check calls it too.
    ///
    /// @return `true` if the copy is older than the bound
    public boolean refresh() {
        boolean old = copy.ageNanos(clock.getAsLong()) > maxAgeNanos;
        if (stale.compareAndSet(!old, old)) {
            if (old) {
                LOG.warn("The copy of the published totals is older than {} ms: {}", maxAgeNanos / 1_000_000L,
                        whenStale == WhenStale.REJECT ? "orders that add exposure under a firm-wide or account limit "
                                + "are rejected" : "orders are checked against it as it is");
            } else {
                LOG.info("The copy of the published totals is fresh again");
            }
        }
        return old;
    }

    /// Whether a firm's rule (N-2F, R-2's firm layer) is affected by a stale copy: the firm has a
    /// session on another gateway. A firm wholly on this gateway is counted exactly.
    ///
    /// @param firmId the firm
    /// @return `true` if so
    public boolean firmShared(final int firmId) {
        return firmId != 0 && firmOnOtherGateways.test(firmId);
    }

    /// Counts an order rejected for a stale copy.
    void rejected() {
        rejected.incrementAndGet();
    }

    /// How many orders were rejected for a stale copy.
    ///
    /// @return the count
    public long rejectedCount() {
        return rejected.get();
    }

    /// Whether the copy was older than the bound when last asked.
    ///
    /// @return `true` if stale
    public boolean stale() {
        return stale.get();
    }

    /// The copy's age now.
    ///
    /// @return the age in nanoseconds, `Long.MAX_VALUE` with no copy
    public long ageNanos() {
        return copy.ageNanos(clock.getAsLong());
    }
}
