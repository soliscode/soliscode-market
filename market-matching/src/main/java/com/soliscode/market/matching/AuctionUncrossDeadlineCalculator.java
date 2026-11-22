/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;

import com.soliscode.market.api.VenueClock;

/// Computes the absolute `nanoTime` deadline for the next auction
/// uncross for an instrument, given its schedule and the current
/// wall-clock instant.
///
/// Used by the production `TradingScheduler` to populate the
/// `auctionUncrossDeadlineNanos` field on `STATE_TRANSITION` commands
/// so [InstrumentStateStore#setAuctionUncrossDeadlineNanos(long)] and
/// the session-side `PhaseSnapshot.auctionUncrossDeadlineNanos` field
/// can be updated atomically when the COLLECTING sub-phase begins.
///
/// `System.nanoTime()` is monotonic; wall-clock time is not. The
/// calculator computes the wall-clock deadline (e.g. `09:30:30 ET`
/// today) and then adds the remaining wall-clock delta to the
/// **current** `System.nanoTime()` reading. The injected `Clock` is
/// the source of truth for wall-clock time so tests can use
/// `Clock.fixed(...)` or `Clock.offset(...)` for determinism.
///
/// Thread safety: this class is stateless after construction and is
/// safe for concurrent use.
public final class AuctionUncrossDeadlineCalculator {

    private final ZoneId zoneId;
    private final VenueClock clock;

    /// Creates a calculator bound to the given venue zone and clock.
    ///
    /// @param zoneIdArg venue zone (e.g. `America/New_York`)
    /// @param clockArg  wall-clock source — pass `Clock.systemUTC()` (or
    ///               equivalent) in production and `Clock.fixed(...)`
    ///               in tests
    public AuctionUncrossDeadlineCalculator(final ZoneId zoneIdArg, final Clock clockArg) {
        this(zoneIdArg, VenueClock.of(clockArg));
    }

    /// Creates a calculator bound to the given venue zone and venue clock (T-0218). A deadline
    /// is a point in venue time; the `nanoTime` returned is when the venue clock reaches it,
    /// which on a clock running at another speed is not the same span of real time.
    ///
    /// @param zoneIdArg venue zone
    /// @param clockArg  the venue clock
    public AuctionUncrossDeadlineCalculator(final ZoneId zoneIdArg, final VenueClock clockArg) {
        this.zoneId = zoneIdArg;
        this.clock = clockArg;
    }

    /// Returns the `nanoTime` deadline for the next opening uncross
    /// (today or tomorrow if today's has already passed).
    ///
    /// @param openingUncrossTime venue-zoned opening-uncross time
    /// @return absolute `nanoTime` deadline
    public long nextOpeningUncrossNanos(final LocalTime openingUncrossTime) {
        return computeNanoDeadline(openingUncrossTime);
    }

    /// Returns the `nanoTime` deadline for the next closing uncross
    /// (today or tomorrow if today's has already passed).
    ///
    /// @param closingUncrossTime venue-zoned closing-uncross time
    /// @return absolute `nanoTime` deadline
    public long nextClosingUncrossNanos(final LocalTime closingUncrossTime) {
        return computeNanoDeadline(closingUncrossTime);
    }

    /// Returns the `nanoTime` deadline for an arbitrary auction
    /// boundary expressed as a venue-zoned `LocalTime` (used for
    /// intraday auctions, where the boundary is a single configurable
    /// time per occurrence).
    ///
    /// @param targetTime venue-zoned target uncross time
    /// @return absolute `nanoTime` deadline
    public long nextDeadlineNanos(final LocalTime targetTime) {
        return computeNanoDeadline(targetTime);
    }

    private long computeNanoDeadline(final LocalTime targetTime) {
        Instant now = clock.instant();
        ZonedDateTime nowZoned = now.atZone(zoneId);
        ZonedDateTime targetZoned = nowZoned
                .withHour(targetTime.getHour())
                .withMinute(targetTime.getMinute())
                .withSecond(targetTime.getSecond())
                .withNano(targetTime.getNano());
        if (!targetZoned.isAfter(nowZoned)) {
            targetZoned = targetZoned.plusDays(1);
        }
        long deltaNanos = clock.toRealNanos(Duration.between(now, targetZoned.toInstant()).toNanos());
        long nowNanos = System.nanoTime();
        return deltaNanos >= Long.MAX_VALUE - nowNanos ? Long.MAX_VALUE : nowNanos + deltaNanos;
    }
}
