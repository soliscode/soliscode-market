package com.soliscode.market.app.config;

import java.time.ZoneId;
import java.util.List;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;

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
        @Nullable String mode
) {
    /// The default of `timezone`: the zone of the default equity schedule
    /// (`InstrumentsProperties.InstrumentConfig.Schedule.equityDefaults()`).
    public static final String DEFAULT_TIMEZONE = "America/New_York";

    /// Applies the default.
    public TradingScheduleProperties {
        timezone = timezone != null && !timezone.isBlank() ? timezone : DEFAULT_TIMEZONE;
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
