/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.ZoneId;
import java.util.List;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

import com.soliscode.market.app.config.InstrumentsProperties.InstrumentConfig.Auctions;
import com.soliscode.market.app.config.InstrumentsProperties.InstrumentConfig.BreakState;

/// `market.trading-schedule.*` daily trading schedule (T-0145 — formerly
/// the `MarketProperties.TradingSchedule` nested record). The scheduler
/// drives instruments through: PRE_OPEN, OPENING_AUCTION(COLLECTING),
/// OPENING_AUCTION(UNCROSSING), then auto CONTINUOUS,
/// CLOSING_AUCTION(COLLECTING), CLOSING_AUCTION(UNCROSSING), auto CLOSED,
/// POST_CLOSE.
///
/// All times are in the configured timezone. Per-instrument overrides
/// replace individual phase times while keeping the same phase sequence.
///
/// @param timezone IANA timezone for all schedule times; `America/New_York` when left out, the zone
///        the default equity schedule's times are written in (T-0280)
/// @param preOpen pre-open phase start time
/// @param openingAuctionCollecting opening auction collecting start time
/// @param openingAuctionUncrossing opening auction uncrossing start time
/// @param closingAuctionCollecting closing auction collecting start time
/// @param closingAuctionUncrossing closing auction uncrossing start time
/// @param postClose post-close phase start time
/// @param intradayAuctions intraday auction definitions
/// @param overrides per-instrument schedule overrides
/// @param mode T-0256: `DAILY` (the default) or `CONTINUOUS`, for every instrument that does not
///        set its own `schedule-mode`; see [ScheduleMode]
/// @param opensPreviousDay T-0291: the default of an instrument schedule's `opens-previous-day`
///        (false when left out)
/// @param auctions T-0291: the default of an instrument schedule's `auctions` (`ALL` when left out)
/// @param breakState T-0291: the default of an instrument schedule's `break-state` (`PRE_OPEN` when
///        left out)
@ConfigurationProperties(prefix = "market.trading-schedule")
public record TradingScheduleProperties(
        String timezone,
        String preOpen,
        String openingAuctionCollecting,
        String openingAuctionUncrossing,
        String closingAuctionCollecting,
        String closingAuctionUncrossing,
        String postClose,
        List<IntradayAuction> intradayAuctions,
        List<ScheduleOverride> overrides,
        @Nullable String mode,
        @Nullable Boolean opensPreviousDay,
        @Nullable Auctions auctions,
        @Nullable BreakState breakState
) {
    /// The default of `timezone`: the zone of the default equity schedule
    /// (`InstrumentsProperties.InstrumentConfig.Schedule.equityDefaults()`).
    public static final String DEFAULT_TIMEZONE = "America/New_York";

    /// Applies the default.
    @ConstructorBinding
    public TradingScheduleProperties {
        timezone = timezone != null && !timezone.isBlank() ? timezone : DEFAULT_TIMEZONE;
    }

    /// The settings before T-0291, without the session defaults.
    ///
    /// @param timezoneArg the venue's time zone
    /// @param preOpenArg pre-open phase start time
    /// @param openingAuctionCollectingArg opening auction collecting start time
    /// @param openingAuctionUncrossingArg opening auction uncrossing start time
    /// @param closingAuctionCollectingArg closing auction collecting start time
    /// @param closingAuctionUncrossingArg closing auction uncrossing start time
    /// @param postCloseArg post-close phase start time
    /// @param intradayAuctionsArg intraday auction definitions
    /// @param overridesArg per-instrument schedule overrides
    /// @param modeArg `DAILY` or `CONTINUOUS`
    public TradingScheduleProperties(final String timezoneArg, final String preOpenArg,
            final String openingAuctionCollectingArg, final String openingAuctionUncrossingArg,
            final String closingAuctionCollectingArg, final String closingAuctionUncrossingArg,
            final String postCloseArg, final List<IntradayAuction> intradayAuctionsArg,
            final List<ScheduleOverride> overridesArg, final @Nullable String modeArg) {
        this(timezoneArg, preOpenArg, openingAuctionCollectingArg, openingAuctionUncrossingArg,
                closingAuctionCollectingArg, closingAuctionUncrossingArg, postCloseArg, intradayAuctionsArg,
                overridesArg, modeArg, null, null, null);
    }

    /// T-0291: whether an instrument's session opens the previous day, when its schedule does not say.
    ///
    /// @return `opens-previous-day`, false when left out
    public boolean opensPreviousDayOrDefault() {
        return Boolean.TRUE.equals(opensPreviousDay);
    }

    /// T-0291: an instrument's auctions, when its schedule does not say.
    ///
    /// @return `auctions`, `ALL` when left out
    public Auctions auctionsOrDefault() {
        return auctions != null ? auctions : Auctions.ALL;
    }

    /// T-0291: an instrument's break state, when its schedule does not say.
    ///
    /// @return `break-state`, `PRE_OPEN` when left out
    public BreakState breakStateOrDefault() {
        return breakState != null ? breakState : BreakState.PRE_OPEN;
    }

    /// The venue's time zone.
    ///
    /// @return the zone of `timezone`
    public ZoneId zoneId() {
        return ZoneId.of(timezone);
    }
    /// Intraday auction definition.
    ///
    /// @param time auction start time
    /// @param collectingDurationSeconds collecting phase duration
    public record IntradayAuction(
            String time,
            int collectingDurationSeconds
    ) {}

    /// Per-instrument schedule override.
    ///
    /// @param instruments instrument IDs to override
    /// @param preOpen overridden pre-open time
    /// @param openingAuctionCollecting overridden opening auction time
    /// @param openingAuctionUncrossing overridden uncrossing time
    /// @param closingAuctionCollecting overridden closing auction time
    /// @param closingAuctionUncrossing overridden closing uncrossing time
    /// @param postClose overridden post-close time
    public record ScheduleOverride(
            List<Integer> instruments,
            String preOpen,
            String openingAuctionCollecting,
            String openingAuctionUncrossing,
            String closingAuctionCollecting,
            String closingAuctionUncrossing,
            String postClose
    ) {}
}
