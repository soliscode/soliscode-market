/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

import com.soliscode.market.api.InstrumentReference;
import com.soliscode.market.api.PriceBasis;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.QuotePresentation;
import com.soliscode.market.api.RfqDealerFeedback;
import com.soliscode.market.api.RfqDisclosure;
import com.soliscode.market.api.RfqQuoteLife;
import com.soliscode.market.api.RfqWindowType;
import com.soliscode.market.api.SecurityIdSource;

/// Binds the `market.instruments` list of per-instrument definitions
/// (T-0145 — formerly the `MarketProperties.instruments` root component
/// and `MarketProperties.InstrumentConfig` nested record). The prefix is
/// `market` because the list is keyed directly under `market:`; the
/// binder only binds the declared `instruments` component.
///
/// @param instruments instrument definitions; null when the list is absent
@ConfigurationProperties(prefix = "market")
public record InstrumentsProperties(
        @Nullable List<InstrumentConfig> instruments
) {
    /// Per-instrument configuration.
    ///
    /// @param id instrument ID
    /// @param symbol instrument symbol
    /// @param tickSize retired (T-0290, ADR 046): the tick in raw 0.0001 units. Start-up refuses it
    ///        and gives the decimal [#tick] to set instead.
    /// @param minPrice retired (T-0290): the lowest price in raw 0.0001 units; see [#lowestPrice]
    /// @param maxPrice retired (T-0290): the highest price in raw 0.0001 units; see [#highestPrice]
    /// @param minQty minimum order quantity
    /// @param maxQty maximum order quantity
    /// @param lotSize lot size
    /// @param priceBand per-instrument price band settings
    /// @param minDisplayQty minimum display quantity for iceberg orders
    /// @param shard matching shard assignment
    /// @param tradingMode trading mode (ORDER, RFQ, BOTH)
    /// @param rfq per-instrument RFQ settings
    /// @param groupId Feature 033 instrument-group assignment; null →
    ///        `InstrumentGroup.DEFAULT_GROUP_ID`
    /// @param schedule Feature 035 per-instrument trading schedule;
    ///        null = inherit `Schedule.equityDefaults()`
    /// @param eod Feature 029 per-instrument settlement settings; null = the defaults
    /// @param scheduleMode T-0256: `DAILY` or `CONTINUOUS`; null = the venue's
    ///        `market.trading-schedule.mode`
    /// @param priceBasis T-0289: what the price is a price of, for the notional: `PER_UNIT` or
    ///        `PERCENT_OF_PAR`; null = the group's, else `PER_UNIT`
    /// @param contractMultiplier T-0289: the contract multiplier in the notional, 1 or more;
    ///        null = the group's, else 1
    /// @param tick T-0290: the price increment as a decimal, e.g. `"0.01"` or `"0.00390625"`
    ///        (1/256); required, at most 9 decimals
    /// @param lowestPrice T-0290: the lowest price an order may have, as a decimal; null = no limit
    /// @param highestPrice T-0290: the highest price an order may have, as a decimal; null = no limit
    /// @param reference Feature 041 (T-0294): the instrument's reference data (security type and id,
    ///        coupon, dates, currency); null = none
    public record InstrumentConfig(
            int id,
            String symbol,
            @Nullable Integer tickSize,
            @Nullable Long minPrice,
            @Nullable Long maxPrice,
            @Nullable Long minQty,
            @Nullable Long maxQty,
            @Nullable Integer lotSize,
            @Nullable PriceBandInstrument priceBand,
            @Nullable Integer minDisplayQty,
            int shard,
            @Nullable String tradingMode,
            @Nullable RfqInstrumentConfig rfq,
            @Nullable String groupId,
            @Nullable Schedule schedule,
            @Nullable EodInstrument eod,
            @Nullable String scheduleMode,
            @Nullable PriceBasis priceBasis,
            @Nullable Long contractMultiplier,
            @Nullable String tick,
            @Nullable String lowestPrice,
            @Nullable String highestPrice,
            @Nullable ReferenceConfig reference
    ) {
        /// The settlement lag of an instrument that configures none (T+2).
        public static final int DEFAULT_SETTLEMENT_LAG_DAYS = 2;

        /// Canonical constructor — `@ConstructorBinding` is required
        /// because the record declares additional convenience
        /// constructors; without it Spring's record binding silently
        /// produces null under mixed CLI+YAML sources.
        @ConstructorBinding
        public InstrumentConfig { }

        /// The instrument without reference data (before T-0294).
        ///
        /// @param idArg                 instrument id
        /// @param symbolArg             instrument symbol
        /// @param tickSizeArg           retired raw tick size (refused when set)
        /// @param minPriceArg           retired raw minimum price (refused when set)
        /// @param maxPriceArg           retired raw maximum price (refused when set)
        /// @param minQtyArg             minimum order quantity, or null
        /// @param maxQtyArg             maximum order quantity, or null
        /// @param lotSizeArg            lot size, or null
        /// @param priceBandArg          price-band settings, or null
        /// @param minDisplayQtyArg      minimum display quantity, or null
        /// @param shardArg              matching shard assignment
        /// @param tradingModeArg        trading mode, or null
        /// @param rfqArg                RFQ configuration, or null
        /// @param groupIdArg            instrument group, or null
        /// @param scheduleArg           trading schedule, or null
        /// @param eodArg                settlement settings, or null
        /// @param scheduleModeArg       `DAILY` or `CONTINUOUS`, or null
        /// @param priceBasisArg         price basis, or null
        /// @param contractMultiplierArg contract multiplier, or null
        /// @param tickArg               the tick as a decimal
        /// @param lowestPriceArg        the lowest price as a decimal, or null
        /// @param highestPriceArg       the highest price as a decimal, or null
        public InstrumentConfig(final int idArg, final String symbolArg, final @Nullable Integer tickSizeArg,
                                final @Nullable Long minPriceArg, final @Nullable Long maxPriceArg,
                                final @Nullable Long minQtyArg, final @Nullable Long maxQtyArg,
                                final @Nullable Integer lotSizeArg, final @Nullable PriceBandInstrument priceBandArg,
                                final @Nullable Integer minDisplayQtyArg, final int shardArg,
                                final @Nullable String tradingModeArg, final @Nullable RfqInstrumentConfig rfqArg,
                                final @Nullable String groupIdArg, final @Nullable Schedule scheduleArg,
                                final @Nullable EodInstrument eodArg, final @Nullable String scheduleModeArg,
                                final @Nullable PriceBasis priceBasisArg, final @Nullable Long contractMultiplierArg,
                                final @Nullable String tickArg, final @Nullable String lowestPriceArg,
                                final @Nullable String highestPriceArg) {
            this(idArg, symbolArg, tickSizeArg, minPriceArg, maxPriceArg, minQtyArg, maxQtyArg, lotSizeArg,
                    priceBandArg, minDisplayQtyArg, shardArg, tradingModeArg, rfqArg, groupIdArg, scheduleArg, eodArg,
                    scheduleModeArg, priceBasisArg, contractMultiplierArg, tickArg, lowestPriceArg, highestPriceArg,
                    null);
        }

        /// Pre-Feature-035 convenience constructor preserving the
        /// 14-arg shape (no `schedule`). Defaults `schedule` to null;
        /// callers should resolve via [#scheduleOrDefault()] which
        /// returns equity-style defaults when absent.
        ///
        /// @param idArg            instrument id
        /// @param symbolArg        instrument symbol
        /// @param tickSizeArg      tick size
        /// @param minPriceArg      minimum price, or null for no limit
        /// @param maxPriceArg      maximum price, or null for no limit
        /// @param minQtyArg        minimum order quantity, or null
        /// @param maxQtyArg        maximum order quantity, or null
        /// @param lotSizeArg       lot size, or null
        /// @param priceBandArg     price-band settings, or null
        /// @param minDisplayQtyArg minimum display quantity, or null
        /// @param shardArg         matching shard assignment
        /// @param tradingModeArg   trading mode, or null
        /// @param rfqArg           RFQ configuration, or null
        /// @param groupIdArg       instrument-group id, or null
        public InstrumentConfig(final int idArg,
                                final String symbolArg,
                                final int tickSizeArg,
                                final @Nullable Long minPriceArg,
                                final @Nullable Long maxPriceArg,
                                final @Nullable Long minQtyArg,
                                final @Nullable Long maxQtyArg,
                                final @Nullable Integer lotSizeArg,
                                final @Nullable PriceBandInstrument priceBandArg,
                                final @Nullable Integer minDisplayQtyArg,
                                final int shardArg,
                                final @Nullable String tradingModeArg,
                                final @Nullable RfqInstrumentConfig rfqArg,
                                final @Nullable String groupIdArg) {
            this(idArg, symbolArg, tickSizeArg, minPriceArg, maxPriceArg, minQtyArg, maxQtyArg,
                    lotSizeArg, priceBandArg, minDisplayQtyArg, shardArg, tradingModeArg,
                    rfqArg, groupIdArg, null, null, null, null, null);
        }

        /// Pre-T-0246 convenience constructor preserving the 15-arg shape (no `eod`).
        ///
        /// @param idArg            instrument id
        /// @param symbolArg        instrument symbol
        /// @param tickSizeArg      tick size
        /// @param minPriceArg      minimum price, or null for no limit
        /// @param maxPriceArg      maximum price, or null for no limit
        /// @param minQtyArg        minimum order quantity, or null
        /// @param maxQtyArg        maximum order quantity, or null
        /// @param lotSizeArg       lot size, or null
        /// @param priceBandArg     price-band settings, or null
        /// @param minDisplayQtyArg minimum display quantity, or null
        /// @param shardArg         matching shard assignment
        /// @param tradingModeArg   trading mode, or null
        /// @param rfqArg           RFQ configuration, or null
        /// @param groupIdArg       instrument-group id, or null
        /// @param scheduleArg      trading schedule, or null
        public InstrumentConfig(final int idArg,
                                final String symbolArg,
                                final int tickSizeArg,
                                final @Nullable Long minPriceArg,
                                final @Nullable Long maxPriceArg,
                                final @Nullable Long minQtyArg,
                                final @Nullable Long maxQtyArg,
                                final @Nullable Integer lotSizeArg,
                                final @Nullable PriceBandInstrument priceBandArg,
                                final @Nullable Integer minDisplayQtyArg,
                                final int shardArg,
                                final @Nullable String tradingModeArg,
                                final @Nullable RfqInstrumentConfig rfqArg,
                                final @Nullable String groupIdArg,
                                final @Nullable Schedule scheduleArg) {
            this(idArg, symbolArg, tickSizeArg, minPriceArg, maxPriceArg, minQtyArg, maxQtyArg,
                    lotSizeArg, priceBandArg, minDisplayQtyArg, shardArg, tradingModeArg,
                    rfqArg, groupIdArg, scheduleArg, null);
        }

        /// Pre-T-0256 convenience constructor preserving the 16-arg shape (no `scheduleMode`).
        ///
        /// @param idArg            instrument id
        /// @param symbolArg        instrument symbol
        /// @param tickSizeArg      tick size
        /// @param minPriceArg      minimum price, or null for no limit
        /// @param maxPriceArg      maximum price, or null for no limit
        /// @param minQtyArg        minimum order quantity, or null
        /// @param maxQtyArg        maximum order quantity, or null
        /// @param lotSizeArg       lot size, or null
        /// @param priceBandArg     price-band settings, or null
        /// @param minDisplayQtyArg minimum display quantity, or null
        /// @param shardArg         matching shard assignment
        /// @param tradingModeArg   trading mode, or null
        /// @param rfqArg           RFQ configuration, or null
        /// @param groupIdArg       instrument-group id, or null
        /// @param scheduleArg      trading schedule, or null
        /// @param eodArg           settlement settings, or null
        public InstrumentConfig(final int idArg,
                                final String symbolArg,
                                final int tickSizeArg,
                                final @Nullable Long minPriceArg,
                                final @Nullable Long maxPriceArg,
                                final @Nullable Long minQtyArg,
                                final @Nullable Long maxQtyArg,
                                final @Nullable Integer lotSizeArg,
                                final @Nullable PriceBandInstrument priceBandArg,
                                final @Nullable Integer minDisplayQtyArg,
                                final int shardArg,
                                final @Nullable String tradingModeArg,
                                final @Nullable RfqInstrumentConfig rfqArg,
                                final @Nullable String groupIdArg,
                                final @Nullable Schedule scheduleArg,
                                final @Nullable EodInstrument eodArg) {
            this(idArg, symbolArg, tickSizeArg, minPriceArg, maxPriceArg, minQtyArg, maxQtyArg,
                    lotSizeArg, priceBandArg, minDisplayQtyArg, shardArg, tradingModeArg,
                    rfqArg, groupIdArg, scheduleArg, eodArg, null, null, null);
        }

        /// Pre-T-0289 convenience constructor preserving the 17-arg shape (no `priceBasis`,
        /// `contractMultiplier`).
        ///
        /// @param idArg            instrument id
        /// @param symbolArg        instrument symbol
        /// @param tickSizeArg      tick size
        /// @param minPriceArg      minimum price, or null for no limit
        /// @param maxPriceArg      maximum price, or null for no limit
        /// @param minQtyArg        minimum order quantity, or null
        /// @param maxQtyArg        maximum order quantity, or null
        /// @param lotSizeArg       lot size, or null
        /// @param priceBandArg     price-band settings, or null
        /// @param minDisplayQtyArg minimum display quantity, or null
        /// @param shardArg         matching shard assignment
        /// @param tradingModeArg   trading mode, or null
        /// @param rfqArg           RFQ configuration, or null
        /// @param groupIdArg       instrument-group id, or null
        /// @param scheduleArg      trading schedule, or null
        /// @param eodArg           settlement settings, or null
        /// @param scheduleModeArg  `DAILY` or `CONTINUOUS`, or null
        public InstrumentConfig(final int idArg,
                                final String symbolArg,
                                final int tickSizeArg,
                                final @Nullable Long minPriceArg,
                                final @Nullable Long maxPriceArg,
                                final @Nullable Long minQtyArg,
                                final @Nullable Long maxQtyArg,
                                final @Nullable Integer lotSizeArg,
                                final @Nullable PriceBandInstrument priceBandArg,
                                final @Nullable Integer minDisplayQtyArg,
                                final int shardArg,
                                final @Nullable String tradingModeArg,
                                final @Nullable RfqInstrumentConfig rfqArg,
                                final @Nullable String groupIdArg,
                                final @Nullable Schedule scheduleArg,
                                final @Nullable EodInstrument eodArg,
                                final @Nullable String scheduleModeArg) {
            this(idArg, symbolArg, tickSizeArg, minPriceArg, maxPriceArg, minQtyArg, maxQtyArg,
                    lotSizeArg, priceBandArg, minDisplayQtyArg, shardArg, tradingModeArg,
                    rfqArg, groupIdArg, scheduleArg, eodArg, scheduleModeArg, null, null);
        }

        /// The configuration in the form before T-0290: the tick and price limits in raw 0.0001
        /// units, as Java callers (tests) built it. They are converted to the decimal form.
        ///
        /// @param idArg                 instrument id
        /// @param symbolArg             instrument symbol
        /// @param tickSizeArg           tick in 0.0001 units
        /// @param minPriceArg           lowest price in 0.0001 units, or null for no limit
        /// @param maxPriceArg           highest price in 0.0001 units, or null for no limit
        /// @param minQtyArg             minimum order quantity, or null
        /// @param maxQtyArg             maximum order quantity, or null
        /// @param lotSizeArg            lot size, or null
        /// @param priceBandArg          price-band settings, or null
        /// @param minDisplayQtyArg      minimum display quantity, or null
        /// @param shardArg              matching shard assignment
        /// @param tradingModeArg        trading mode, or null
        /// @param rfqArg                RFQ configuration, or null
        /// @param groupIdArg            instrument-group id, or null
        /// @param scheduleArg           trading schedule, or null
        /// @param eodArg                settlement settings, or null
        /// @param scheduleModeArg       `DAILY` or `CONTINUOUS`, or null
        /// @param priceBasisArg         price basis, or null
        /// @param contractMultiplierArg contract multiplier, or null
        public InstrumentConfig(final int idArg, final String symbolArg, final int tickSizeArg,
                                final @Nullable Long minPriceArg, final @Nullable Long maxPriceArg,
                                final @Nullable Long minQtyArg, final @Nullable Long maxQtyArg,
                                final @Nullable Integer lotSizeArg, final @Nullable PriceBandInstrument priceBandArg,
                                final @Nullable Integer minDisplayQtyArg, final int shardArg,
                                final @Nullable String tradingModeArg, final @Nullable RfqInstrumentConfig rfqArg,
                                final @Nullable String groupIdArg, final @Nullable Schedule scheduleArg,
                                final @Nullable EodInstrument eodArg, final @Nullable String scheduleModeArg,
                                final @Nullable PriceBasis priceBasisArg, final @Nullable Long contractMultiplierArg) {
            this(idArg, symbolArg, null, null, null, minQtyArg, maxQtyArg, lotSizeArg, priceBandArg,
                    minDisplayQtyArg, shardArg, tradingModeArg, rfqArg, groupIdArg, scheduleArg, eodArg,
                    scheduleModeArg, priceBasisArg, contractMultiplierArg,
                    fromRawUnits((long) tickSizeArg), minPriceArg != null ? fromRawUnits(minPriceArg) : null,
                    maxPriceArg != null ? fromRawUnits(maxPriceArg) : null);
        }

        /// A value in the retired raw 0.0001 units as a decimal: `10000` is `"1"`.
        ///
        /// @param rawUnits the value × 10,000
        /// @return the decimal
        public static String fromRawUnits(final long rawUnits) {
            return BigDecimal.valueOf(rawUnits, 4).stripTrailingZeros().toPlainString();
        }

        /// The tick as a price ([PriceScale]); 0 when [#tick] is absent (start-up refuses that).
        ///
        /// @return the tick
        public long tickUnits() {
            return tick != null ? PriceScale.parse(tick) : 0L;
        }

        /// The lowest price as a price ([PriceScale]); 0 when there is no limit.
        ///
        /// @return the lowest price, or 0
        public long lowestPriceUnits() {
            return lowestPrice != null ? PriceScale.parse(lowestPrice) : 0L;
        }

        /// The highest price as a price ([PriceScale]); 0 when there is no limit.
        ///
        /// @return the highest price, or 0
        public long highestPriceUnits() {
            return highestPrice != null ? PriceScale.parse(highestPrice) : 0L;
        }

        /// The instrument's settlement lag (Feature 029 Rule EOD-12): the number of business
        /// days from a trade's date to its settlement date.
        ///
        /// @return `eod.settlement-lag-days`, or 2 (T+2) when it is not set
        /// @throws IllegalStateException if it is negative
        public int settlementLagDays() {
            Integer lag = eod == null ? null : eod.settlementLagDays();
            if (lag == null) {
                return DEFAULT_SETTLEMENT_LAG_DAYS;
            }
            if (lag < 0) {
                throw new IllegalStateException("market.instruments[" + symbol + "].eod.settlement-lag-days: "
                        + lag + " is negative");
            }
            return lag;
        }

        /// The instrument's reference data, or none.
        ///
        /// @return the reference data
        /// @throws IllegalArgumentException if a coupon or date does not parse (start-up refuses it)
        public InstrumentReference referenceOrNone() {
            return reference != null ? reference.toReference() : InstrumentReference.NONE;
        }

        /// Per-instrument reference data (Feature 041, T-0294), in the settings' form.
        ///
        /// @param securityType     FIX SecurityType (167), e.g. `TNOTE`
        /// @param securityId       FIX SecurityID (48), e.g. a CUSIP
        /// @param securityIdSource FIX SecurityIDSource (22)
        /// @param couponRate       CouponRate (223), a percent as a decimal string, e.g. `"4.125"`
        /// @param maturityDate     MaturityDate (541), `YYYY-MM-DD`
        /// @param issueDate        IssueDate (225), `YYYY-MM-DD`
        /// @param currency         Currency (15), ISO 4217
        public record ReferenceConfig(
                @Nullable String securityType,
                @Nullable String securityId,
                @Nullable SecurityIdSource securityIdSource,
                @Nullable String couponRate,
                @Nullable String maturityDate,
                @Nullable String issueDate,
                @Nullable String currency) {

            /// The reference data.
            ///
            /// @return the reference data
            /// @throws IllegalArgumentException naming the field, if a coupon or date does not parse
            public InstrumentReference toReference() {
                return new InstrumentReference(securityType, securityId, securityIdSource,
                        couponRate == null ? null : decimal("coupon-rate", couponRate),
                        maturityDate == null ? null : date("maturity-date", maturityDate),
                        issueDate == null ? null : date("issue-date", issueDate), currency);
            }

            private static BigDecimal decimal(final String key, final String value) {
                try {
                    return new BigDecimal(value.trim());
                } catch (final NumberFormatException e) {
                    throw new IllegalArgumentException(key + " " + value + " is not a decimal", e);
                }
            }

            private static LocalDate date(final String key, final String value) {
                try {
                    return LocalDate.parse(value.trim());
                } catch (final DateTimeParseException e) {
                    throw new IllegalArgumentException(key + " " + value + " is not a date (YYYY-MM-DD)", e);
                }
            }
        }

        /// Per-instrument settlement settings (Feature 029).
        ///
        /// @param settlementLagDays business days from trade date to settlement date; null = 2
        /// @param settlementMode T-0253: `EOD_BATCH` or `CONTINUOUS`; null = the venue's
        ///        `market.eod.settlement-mode`
        public record EodInstrument(@Nullable Integer settlementLagDays, @Nullable String settlementMode) {

            /// Canonical constructor — `@ConstructorBinding` is required because the record has
            /// a convenience constructor (see `PropertiesBindingTest`).
            @ConstructorBinding
            public EodInstrument { }

            /// Pre-T-0253 convenience constructor (no settlement mode).
            ///
            /// @param settlementLagDaysArg business days from trade date to settlement date
            public EodInstrument(final @Nullable Integer settlementLagDaysArg) {
                this(settlementLagDaysArg, null);
            }
        }

        /// Returns the resolved per-instrument schedule, falling back
        /// to [Schedule#equityDefaults()] when not configured.
        ///
        /// @return the configured schedule, or equity-style defaults when unset
        public Schedule scheduleOrDefault() {
            return schedule != null ? schedule : Schedule.equityDefaults();
        }

        /// T-0291: the instrument's schedule with the venue's defaults for the session keys it
        /// leaves out (`opens-previous-day`, `auctions`, `break-state`).
        ///
        /// @param venue the venue's `market.trading-schedule`
        /// @return the resolved schedule
        public Schedule scheduleWith(final TradingScheduleProperties venue) {
            return scheduleOrDefault().withVenueDefaults(venue);
        }

        /// Per-instrument trading schedule (Feature 035 / TD-24).
        /// All times are in the venue zone supplied by
        /// `market.trading-schedule.timezone`. The `intradayAuctionTimes`
        /// list may be empty for instruments without intraday auctions.
        ///
        /// @param openTime               opening continuous-trading start
        /// @param openingUncrossTime     opening-auction uncross moment
        /// @param preCloseTime           pre-close phase start
        /// @param closingUncrossTime     closing-auction uncross moment
        /// @param postCloseEndTime       post-close phase end (CLOSED); the end of the trading day
        /// @param intradayAuctionTimes   ordered list of intraday auction times
        /// @param opensPreviousDay       T-0291: the session for trading date D opens on D−1 at
        ///                               `openTime` (every time at or after the open falls on D−1,
        ///                               every earlier one on D); `null` = the venue's default
        /// @param auctions               T-0291: `ALL` (the default) or `NONE`, a day with no
        ///                               opening, closing or intraday call: continuous from the
        ///                               open to the post-close end; `null` = the venue's default
        /// @param breakState             T-0291: the state from the end of day until the next open,
        ///                               `PRE_OPEN` (the default: orders accepted) or `CLOSED`;
        ///                               `null` = the venue's default
        public record Schedule(
                LocalTime openTime,
                @Nullable LocalTime openingUncrossTime,
                @Nullable LocalTime preCloseTime,
                @Nullable LocalTime closingUncrossTime,
                LocalTime postCloseEndTime,
                @Nullable List<LocalTime> intradayAuctionTimes,
                @Nullable Boolean opensPreviousDay,
                @Nullable Auctions auctions,
                @Nullable BreakState breakState
        ) {
            /// Canonical constructor — `@ConstructorBinding` is required
            /// because the record exposes a convenience constructor; per
            /// the project's nested-record fragility note. T-0291: a day without auctions needs
            /// only its open and post-close end; its other times are the post-close end.
            @ConstructorBinding
            public Schedule {
                if (intradayAuctionTimes == null) {
                    intradayAuctionTimes = List.of();
                }
                if (auctions == Auctions.NONE) {
                    intradayAuctionTimes = List.of();
                    openingUncrossTime = openingUncrossTime != null ? openingUncrossTime : openTime;
                    preCloseTime = preCloseTime != null ? preCloseTime : postCloseEndTime;
                    closingUncrossTime = closingUncrossTime != null ? closingUncrossTime : postCloseEndTime;
                }
            }

            /// A schedule before T-0291: the session opens on its trading date, with auctions.
            ///
            /// @param openTimeArg             opening continuous-trading start
            /// @param openingUncrossTimeArg   opening-auction uncross moment
            /// @param preCloseTimeArg         pre-close phase start
            /// @param closingUncrossTimeArg   closing-auction uncross moment
            /// @param postCloseEndTimeArg     post-close phase end
            /// @param intradayAuctionTimesArg intraday auction times, or `null`
            public Schedule(final LocalTime openTimeArg, final LocalTime openingUncrossTimeArg,
                    final LocalTime preCloseTimeArg, final LocalTime closingUncrossTimeArg,
                    final LocalTime postCloseEndTimeArg, final @Nullable List<LocalTime> intradayAuctionTimesArg) {
                this(openTimeArg, openingUncrossTimeArg, preCloseTimeArg, closingUncrossTimeArg, postCloseEndTimeArg,
                        intradayAuctionTimesArg, null, null, null);
            }

            /// This schedule with the venue's defaults for the keys it leaves out: the T-0291 session
            /// keys, and (T-0338) each time, which takes the venue's default schedule's
            /// ([#equityDefaults()]), as an instrument with no schedule does. On a day without
            /// auctions, a call time left out is the open or the post-close end instead.
            ///
            /// @param venue the venue's `market.trading-schedule`
            /// @return the resolved schedule
            public Schedule withVenueDefaults(final TradingScheduleProperties venue) {
                Auctions resolvedAuctions = auctions != null ? auctions : venue.auctionsOrDefault();
                Schedule defaults = equityDefaults();
                // Binding leaves a time the YAML omits null, whatever the component's declared nullness.
                LocalTime open = Objects.requireNonNullElse(openTime, defaults.openTime());
                LocalTime end = Objects.requireNonNullElse(postCloseEndTime, defaults.postCloseEndTime());
                boolean calls = resolvedAuctions != Auctions.NONE;
                return new Schedule(open,
                        calls ? Objects.requireNonNullElse(openingUncrossTime, defaults.openingUncross())
                                : openingUncrossTime,
                        calls ? Objects.requireNonNullElse(preCloseTime, defaults.preClose()) : preCloseTime,
                        calls ? Objects.requireNonNullElse(closingUncrossTime, defaults.closingUncross())
                                : closingUncrossTime,
                        end,
                        intradayAuctionTimes,
                        opensPreviousDay != null ? opensPreviousDay : venue.opensPreviousDayOrDefault(),
                        resolvedAuctions,
                        breakState != null ? breakState : venue.breakStateOrDefault());
            }

            /// T-0338: the times this schedule leaves out that [#withVenueDefaults] takes from the
            /// venue's default schedule, by key (`pre-close-time`, …), in session order. On a day
            /// without auctions only the open and the post-close end are taken.
            ///
            /// @param venue the venue's `market.trading-schedule`
            /// @return the keys; empty when the schedule gives every time it needs
            public List<String> timesLeftOut(final TradingScheduleProperties venue) {
                // Binding leaves a time the YAML omits null, whatever the component's declared nullness.
                @Nullable Object[] times = {openTime, openingUncrossTime, preCloseTime, closingUncrossTime,
                    postCloseEndTime};
                String[] keys = {"open-time", "opening-uncross-time", "pre-close-time", "closing-uncross-time",
                    "post-close-end-time"};
                boolean calls = (auctions != null ? auctions : venue.auctionsOrDefault()) != Auctions.NONE;
                List<String> leftOut = new ArrayList<>();
                for (int i = 0; i < keys.length; i++) {
                    boolean call = i > 0 && i < keys.length - 1;
                    if (times[i] == null && (calls || !call)) {
                        leftOut.add(keys[i]);
                    }
                }
                return leftOut;
            }

            /// Whether the session for a trading date opens the evening before it.
            ///
            /// @return `true` if it does
            public boolean previousDay() {
                return Boolean.TRUE.equals(opensPreviousDay);
            }

            /// Whether the day has no auction calls.
            ///
            /// @return `true` for `auctions: NONE`
            public boolean noAuctions() {
                return auctions == Auctions.NONE;
            }

            /// The state from the end of day until the next open.
            ///
            /// @return the break state; `PRE_OPEN` when not set
            public BreakState breakStateOrDefault() {
                return breakState != null ? breakState : BreakState.PRE_OPEN;
            }

            /// The calendar date a time of this schedule falls on in the session of trading date
            /// `tradingDate`: the day before for a time at or after the open in a session that
            /// opens the previous day, otherwise the trading date itself.
            ///
            /// @param tradingDate the session's trading date
            /// @param time a time of this schedule
            /// @return the calendar date
            public LocalDate dateOf(final LocalDate tradingDate, final LocalTime time) {
                return previousDay() && !time.isBefore(openTime) ? tradingDate.minusDays(1) : tradingDate;
            }

            /// The instant a time of this schedule falls at in the session of trading date
            /// `tradingDate` ([#dateOf]).
            ///
            /// @param tradingDate the session's trading date
            /// @param time a time of this schedule
            /// @param zone the venue's time zone
            /// @return the instant
            public Instant at(final LocalDate tradingDate, final LocalTime time, final ZoneId zone) {
                return dateOf(tradingDate, time).atTime(time).atZone(zone).toInstant();
            }

            /// The opening uncross; the open on a day without auctions.
            ///
            /// @return the time
            public LocalTime openingUncross() {
                return openingUncrossTime != null ? openingUncrossTime : openTime;
            }

            /// The pre-close; the post-close end on a day without auctions.
            ///
            /// @return the time
            public LocalTime preClose() {
                return preCloseTime != null ? preCloseTime : postCloseEndTime;
            }

            /// The closing uncross; the post-close end on a day without auctions.
            ///
            /// @return the time
            public LocalTime closingUncross() {
                return closingUncrossTime != null ? closingUncrossTime : postCloseEndTime;
            }

            /// What is wrong with this schedule (T-0291): its times out of session order (open,
            /// opening uncross, pre-close, closing uncross, post-close end, counted from the open),
            /// or a session of 24 hours or more. A same-day schedule may put its opening uncross
            /// before the open (a pre-open call); its other times must be in order.
            ///
            /// @return the problems; empty when the schedule is valid
            public List<String> problems() {
                List<String> problems = new ArrayList<>();
                long open = sessionNanos(openTime);
                long preClose = sessionNanos(preClose());
                long closingUncross = sessionNanos(closingUncross());
                long end = sessionNanos(postCloseEndTime);
                if (previousDay()) {
                    if (!postCloseEndTime.isBefore(openTime)) {
                        problems.add("post-close-end-time " + postCloseEndTime + " must be before open-time "
                                + openTime + " in a session that opens the previous day (the session is 24 hours"
                                + " or more otherwise)");
                        return problems;
                    }
                    if (sessionNanos(openingUncross()) < open) {
                        problems.add("opening-uncross-time " + openingUncross() + " is before the open");
                    }
                } else if (!openTime.isBefore(postCloseEndTime)) {
                    problems.add("open-time " + openTime + " must be before post-close-end-time " + postCloseEndTime
                            + " (set opens-previous-day for a session that opens the evening before)");
                    return problems;
                }
                if (!noAuctions()) {
                    if (preClose < open) {
                        problems.add("pre-close-time " + preClose() + " is before the open");
                    }
                    if (closingUncross < preClose) {
                        problems.add("closing-uncross-time " + closingUncross() + " is before the pre-close");
                    }
                    if (end < closingUncross) {
                        problems.add("post-close-end-time " + postCloseEndTime + " is before the closing uncross");
                    }
                }
                return problems;
            }

            /// Nanoseconds from the open to `time` within the session: a previous-day session's
            /// times before the open are on the next calendar day.
            private long sessionNanos(final LocalTime time) {
                long nanos = time.toNanoOfDay();
                return previousDay() && time.isBefore(openTime) ? nanos + Duration.ofDays(1).toNanos() : nanos;
            }

            /// Returns equity-style US-ET defaults: 09:30 open,
            /// 09:30:30 opening-uncross, 15:55 pre-close, 16:00
            /// closing-uncross, 16:30 post-close end, no intraday
            /// auctions.
            ///
            /// @return a new equity-style default `Schedule`
            public static Schedule equityDefaults() {
                return new Schedule(
                        LocalTime.of(9, 30),
                        LocalTime.of(9, 30, 30),
                        LocalTime.of(15, 55),
                        LocalTime.of(16, 0),
                        LocalTime.of(16, 30),
                        List.of());
            }

            /// Returns the resolved intraday auction list, never null.
            ///
            /// @return the configured intraday auction times, or an empty list
            public List<LocalTime> intradayAuctionTimesOrEmpty() {
                return intradayAuctionTimes != null ? intradayAuctionTimes : List.of();
            }
        }

        /// T-0291: whether a trading day has auction calls.
        public enum Auctions {
            /// Opening, closing and intraday calls as the schedule gives them (the default).
            ALL,
            /// No calls: continuous from the open to the post-close end.
            NONE
        }

        /// T-0291: the state from the end of day until the next open.
        public enum BreakState {
            /// Orders are accepted and rest until the open (the default).
            PRE_OPEN,
            /// Orders are refused until the open.
            CLOSED
        }

        /// Per-instrument price band settings.
        ///
        /// @param enabled whether price bands are enabled
        /// @param reference price band reference source
        /// @param widthBps band width in basis points
        public record PriceBandInstrument(
                boolean enabled,
                @Nullable PriceBandReference reference,
                int widthBps
        ) {
            /// Price band reference source.
            public enum PriceBandReference {
                /// Use last trade price.
                LAST_TRADE,
                /// Use best opposite price.
                BEST_OPPOSITE
            }
        }

        /// Per-instrument RFQ configuration.
        ///
        /// @param dealers     CompIDs of dealers eligible for this instrument; wins over the group's
        ///                    list (T-0304). Left out or empty: the group's, else every dealer
        /// @param quoteWindow optional per-instrument RFQ quote-window override
        ///                    (Feature 033 / T-0012). Wins over the group-tier
        ///                    override and the venue default when set.
        /// @param quotePresentation optional per-instrument RFQ quote presentation, `LIVE` or
        ///                    `SEALED` (T-0303); wins over the group's and the venue's
        /// @param quoteWindowType optional per-instrument quote window type (T-0304): TIMER,
        ///                    MIN_DEALER, REQUESTER_CLOSE or FIRST_RESPONSE; wins over the group's and
        ///                    the venue's `market.rfq.quote-window.default-type`
        /// @param dealersPerRequestMin optional fewest dealer firms an RFQ on the instrument must reach,
        ///                    1 or more (T-0311); wins over the group's and the venue's
        ///                    `market.rfq.dealers-per-request.min`
        /// @param dealersPerRequestMax optional most dealer firms an RFQ on the instrument may name, from
        ///                    the minimum to `market.rfq.max-dealers` (T-0311); wins over the group's and
        ///                    the venue's `market.rfq.dealers-per-request.max`
        /// @param anonymizationStrategy optional disclosure model of the instrument's RFQs (T-0313):
        ///                    `FULL_DISCLOSURE`, `ANONYMOUS` or `POST_TRADE`; wins over the group's and the
        ///                    venue's `market.rfq.anonymization.strategy`
        /// @param anonymizationMinDealers optional fewest dealer firms an anonymous RFQ on the instrument
        ///                    must reach, from 1 to `market.rfq.max-dealers` (T-0313); wins over the
        ///                    group's and the venue's `market.rfq.anonymization.min-dealers`
        /// @param dealerFeedback optional level of what the losing dealers of the instrument's RFQs learn
        ///                    (T-0314): `NONE`, `TRADED_AWAY`, `COVER` or `BEST`; wins over the group's and
        ///                    the venue's `market.rfq.dealer-feedback`
        /// @param showSizeToDealers optional whether the instrument's RFQ invitations carry the size
        ///                    (T-0312); wins over the group's and the venue's
        ///                    `market.rfq.show-size-to-dealers`
        /// @param minQuoteSize optional smallest size a quote on the instrument may state and an acceptance
        ///                    take (T-0358), 0 or more; wins over the group's and the venue's
        ///                    `market.rfq.min-quote-size`
        /// @param quoteLife optional whether a quote on the instrument may stay good after quoting closes
        ///                    (T-0361), PAST_CLOSE or END_AT_CLOSE; wins over the group's and the venue's
        ///                    `market.rfq.quote-life`
        public record RfqInstrumentConfig(
                @Nullable List<String> dealers,
                @Nullable Duration quoteWindow,
                @Nullable QuotePresentation quotePresentation,
                @Nullable RfqWindowType quoteWindowType,
                @Nullable Integer dealersPerRequestMin,
                @Nullable Integer dealersPerRequestMax,
                @Nullable RfqDisclosure anonymizationStrategy,
                @Nullable Integer anonymizationMinDealers,
                @Nullable RfqDealerFeedback dealerFeedback,
                @Nullable Boolean showSizeToDealers,
                @Nullable Long minQuoteSize,
                @Nullable RfqQuoteLife quoteLife
        ) {

            /// Canonical constructor — must be `@ConstructorBinding` per the
            /// `feedback_record_constructor_binding.md` auto-memory: any
            /// properties record with multiple constructors silently binds
            /// nested fields to null without it.
            @ConstructorBinding
            public RfqInstrumentConfig {}

            /// The configuration before T-0361: no quote life.
            ///
            /// @param dealersArg CompIDs of dealers eligible for this instrument; wins over the group's
            /// @param quoteWindowArg optional per-instrument RFQ quote-window override
            /// @param quotePresentationArg optional per-instrument RFQ quote presentation, `LIVE` or
            /// @param quoteWindowTypeArg optional per-instrument quote window type (T-0304): TIMER,
            /// @param dealersPerRequestMinArg optional fewest dealer firms an RFQ on the instrument must reach,
            /// @param dealersPerRequestMaxArg optional most dealer firms an RFQ on the instrument may name, from
            /// @param anonymizationStrategyArg optional disclosure model of the instrument's RFQs (T-0313):
            /// @param anonymizationMinDealersArg optional fewest dealer firms an anonymous RFQ on the instrument
            /// @param dealerFeedbackArg optional level of what the losing dealers of the instrument's RFQs learn
            /// @param showSizeToDealersArg optional whether the instrument's RFQ invitations carry the size
            /// @param minQuoteSizeArg optional smallest size a quote on the instrument may state
            public RfqInstrumentConfig(final @Nullable List<String> dealersArg,
                                       final @Nullable Duration quoteWindowArg,
                                       final @Nullable QuotePresentation quotePresentationArg,
                                       final @Nullable RfqWindowType quoteWindowTypeArg,
                                       final @Nullable Integer dealersPerRequestMinArg,
                                       final @Nullable Integer dealersPerRequestMaxArg,
                                       final @Nullable RfqDisclosure anonymizationStrategyArg,
                                       final @Nullable Integer anonymizationMinDealersArg,
                                       final @Nullable RfqDealerFeedback dealerFeedbackArg,
                                       final @Nullable Boolean showSizeToDealersArg,
                                       final @Nullable Long minQuoteSizeArg) {
                this(dealersArg, quoteWindowArg, quotePresentationArg, quoteWindowTypeArg, dealersPerRequestMinArg,
                        dealersPerRequestMaxArg, anonymizationStrategyArg, anonymizationMinDealersArg,
                        dealerFeedbackArg, showSizeToDealersArg, minQuoteSizeArg, null);
            }

            /// The configuration before T-0358: no minimum quote size.
            ///
            /// @param dealersArg CompIDs of dealers eligible for this instrument; wins over the group's
            /// @param quoteWindowArg optional per-instrument RFQ quote-window override
            /// @param quotePresentationArg optional per-instrument RFQ quote presentation, `LIVE` or
            /// @param quoteWindowTypeArg optional per-instrument quote window type (T-0304): TIMER,
            /// @param dealersPerRequestMinArg optional fewest dealer firms an RFQ on the instrument must reach,
            /// @param dealersPerRequestMaxArg optional most dealer firms an RFQ on the instrument may name, from
            /// @param anonymizationStrategyArg optional disclosure model of the instrument's RFQs (T-0313):
            /// @param anonymizationMinDealersArg optional fewest dealer firms an anonymous RFQ on the instrument
            /// @param dealerFeedbackArg optional level of what the losing dealers of the instrument's RFQs learn
            /// @param showSizeToDealersArg optional whether the instrument's RFQ invitations carry the size
            public RfqInstrumentConfig(final @Nullable List<String> dealersArg,
                                       final @Nullable Duration quoteWindowArg,
                                       final @Nullable QuotePresentation quotePresentationArg,
                                       final @Nullable RfqWindowType quoteWindowTypeArg,
                                       final @Nullable Integer dealersPerRequestMinArg,
                                       final @Nullable Integer dealersPerRequestMaxArg,
                                       final @Nullable RfqDisclosure anonymizationStrategyArg,
                                       final @Nullable Integer anonymizationMinDealersArg,
                                       final @Nullable RfqDealerFeedback dealerFeedbackArg,
                                       final @Nullable Boolean showSizeToDealersArg) {
                this(dealersArg, quoteWindowArg, quotePresentationArg, quoteWindowTypeArg, dealersPerRequestMinArg,
                        dealersPerRequestMaxArg, anonymizationStrategyArg, anonymizationMinDealersArg,
                        dealerFeedbackArg, showSizeToDealersArg, null);
            }

            /// The configuration before T-0312: no size-disclosure setting.
            ///
            /// @param dealersArg CompIDs of dealers eligible for this instrument; wins over the group's
            /// @param quoteWindowArg optional per-instrument RFQ quote-window override
            /// @param quotePresentationArg optional per-instrument RFQ quote presentation, `LIVE` or
            /// @param quoteWindowTypeArg optional per-instrument quote window type (T-0304): TIMER,
            /// @param dealersPerRequestMinArg optional fewest dealer firms an RFQ on the instrument must reach,
            /// @param dealersPerRequestMaxArg optional most dealer firms an RFQ on the instrument may name, from
            /// @param anonymizationStrategyArg optional disclosure model of the instrument's RFQs (T-0313):
            /// @param anonymizationMinDealersArg optional fewest dealer firms an anonymous RFQ on the instrument
            /// @param dealerFeedbackArg optional level of what the losing dealers of the instrument's RFQs learn
            public RfqInstrumentConfig(final @Nullable List<String> dealersArg,
                                       final @Nullable Duration quoteWindowArg,
                                       final @Nullable QuotePresentation quotePresentationArg,
                                       final @Nullable RfqWindowType quoteWindowTypeArg,
                                       final @Nullable Integer dealersPerRequestMinArg,
                                       final @Nullable Integer dealersPerRequestMaxArg,
                                       final @Nullable RfqDisclosure anonymizationStrategyArg,
                                       final @Nullable Integer anonymizationMinDealersArg,
                                       final @Nullable RfqDealerFeedback dealerFeedbackArg) {
                this(dealersArg, quoteWindowArg, quotePresentationArg, quoteWindowTypeArg, dealersPerRequestMinArg,
                        dealersPerRequestMaxArg, anonymizationStrategyArg, anonymizationMinDealersArg,
                        dealerFeedbackArg, null);
            }

            /// The configuration before T-0314: no dealer-feedback level.
            ///
            /// @param dealersArg              CompIDs of dealers eligible for this instrument
            /// @param quoteWindowArg          per-instrument RFQ quote-window override, or null
            /// @param quotePresentationArg    per-instrument quote presentation, or null
            /// @param quoteWindowTypeArg      per-instrument quote window type, or null
            /// @param dealersPerRequestMinArg per-instrument dealers-per-request minimum, or null
            /// @param dealersPerRequestMaxArg per-instrument dealers-per-request maximum, or null
            /// @param anonymizationStrategyArg per-instrument disclosure model, or null
            /// @param anonymizationMinDealersArg per-instrument anonymous minimum, or null
            public RfqInstrumentConfig(final @Nullable List<String> dealersArg,
                                       final @Nullable Duration quoteWindowArg,
                                       final @Nullable QuotePresentation quotePresentationArg,
                                       final @Nullable RfqWindowType quoteWindowTypeArg,
                                       final @Nullable Integer dealersPerRequestMinArg,
                                       final @Nullable Integer dealersPerRequestMaxArg,
                                       final @Nullable RfqDisclosure anonymizationStrategyArg,
                                       final @Nullable Integer anonymizationMinDealersArg) {
                this(dealersArg, quoteWindowArg, quotePresentationArg, quoteWindowTypeArg, dealersPerRequestMinArg,
                        dealersPerRequestMaxArg, anonymizationStrategyArg, anonymizationMinDealersArg, null);
            }

            /// Legacy constructor preserving the pre-T-0012 single-arg shape
            /// so existing call sites and tests don't break. Defaults
            /// `quoteWindow` to null (no per-instrument override).
            ///
            /// @param dealersArg CompIDs of dealers eligible for this instrument
            public RfqInstrumentConfig(final @Nullable List<String> dealersArg) {
                this(dealersArg, null, null, null, null, null);
            }

            /// The configuration before T-0313: no disclosure model or anonymous minimum.
            ///
            /// @param dealersArg              CompIDs of dealers eligible for this instrument
            /// @param quoteWindowArg          per-instrument RFQ quote-window override, or null
            /// @param quotePresentationArg    per-instrument quote presentation, or null
            /// @param quoteWindowTypeArg      per-instrument quote window type, or null
            /// @param dealersPerRequestMinArg per-instrument dealers-per-request minimum, or null
            /// @param dealersPerRequestMaxArg per-instrument dealers-per-request maximum, or null
            public RfqInstrumentConfig(final @Nullable List<String> dealersArg,
                                       final @Nullable Duration quoteWindowArg,
                                       final @Nullable QuotePresentation quotePresentationArg,
                                       final @Nullable RfqWindowType quoteWindowTypeArg,
                                       final @Nullable Integer dealersPerRequestMinArg,
                                       final @Nullable Integer dealersPerRequestMaxArg) {
                this(dealersArg, quoteWindowArg, quotePresentationArg, quoteWindowTypeArg, dealersPerRequestMinArg,
                        dealersPerRequestMaxArg, null, null);
            }

            /// The configuration before T-0311: no dealers-per-request bounds.
            ///
            /// @param dealersArg           CompIDs of dealers eligible for this instrument
            /// @param quoteWindowArg       per-instrument RFQ quote-window override, or null
            /// @param quotePresentationArg per-instrument quote presentation, or null
            /// @param quoteWindowTypeArg   per-instrument quote window type, or null
            public RfqInstrumentConfig(final @Nullable List<String> dealersArg,
                                       final @Nullable Duration quoteWindowArg,
                                       final @Nullable QuotePresentation quotePresentationArg,
                                       final @Nullable RfqWindowType quoteWindowTypeArg) {
                this(dealersArg, quoteWindowArg, quotePresentationArg, quoteWindowTypeArg, null, null);
            }

            /// The configuration before T-0304: no quote window type.
            ///
            /// @param dealersArg           CompIDs of dealers eligible for this instrument
            /// @param quoteWindowArg       per-instrument RFQ quote-window override, or null
            /// @param quotePresentationArg per-instrument quote presentation, or null
            public RfqInstrumentConfig(final @Nullable List<String> dealersArg,
                                       final @Nullable Duration quoteWindowArg,
                                       final @Nullable QuotePresentation quotePresentationArg) {
                this(dealersArg, quoteWindowArg, quotePresentationArg, null);
            }

            /// The configuration before T-0303: no quote presentation.
            ///
            /// @param dealersArg     CompIDs of dealers eligible for this instrument
            /// @param quoteWindowArg per-instrument RFQ quote-window override, or null
            public RfqInstrumentConfig(final @Nullable List<String> dealersArg,
                                       final @Nullable Duration quoteWindowArg) {
                this(dealersArg, quoteWindowArg, null, null);
            }
        }
    }
}
