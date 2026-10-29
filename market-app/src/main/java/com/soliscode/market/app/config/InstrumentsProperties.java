package com.soliscode.market.app.config;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.List;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

import com.soliscode.market.api.InstrumentReference;
import com.soliscode.market.api.PriceBasis;
import com.soliscode.market.api.PriceScale;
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
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException(key + " " + value + " is not a decimal", e);
                }
            }

            private static LocalDate date(final String key, final String value) {
                try {
                    return LocalDate.parse(value.trim());
                } catch (DateTimeParseException e) {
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

        /// Per-instrument trading schedule (Feature 035 / TD-24).
        /// All times are in the venue zone supplied by
        /// `market.trading-schedule.timezone`. The `intradayAuctionTimes`
        /// list may be empty for instruments without intraday auctions.
        ///
        /// @param openTime               opening continuous-trading start
        /// @param openingUncrossTime     opening-auction uncross moment
        /// @param preCloseTime           pre-close phase start
        /// @param closingUncrossTime     closing-auction uncross moment
        /// @param postCloseEndTime       post-close phase end (CLOSED)
        /// @param intradayAuctionTimes   ordered list of intraday auction times
        public record Schedule(
                LocalTime openTime,
                LocalTime openingUncrossTime,
                LocalTime preCloseTime,
                LocalTime closingUncrossTime,
                LocalTime postCloseEndTime,
                @Nullable List<LocalTime> intradayAuctionTimes
        ) {
            /// Canonical constructor — `@ConstructorBinding` is required
            /// because the record exposes a convenience constructor; per
            /// the project's nested-record fragility note.
            @ConstructorBinding
            public Schedule {
                if (intradayAuctionTimes == null) {
                    intradayAuctionTimes = List.of();
                }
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
        /// @param dealers     CompIDs of dealers eligible for this instrument
        /// @param quoteWindow optional per-instrument RFQ quote-window override
        ///                    (Feature 033 / T-0012). Wins over the group-tier
        ///                    override and the venue default when set.
        public record RfqInstrumentConfig(
                @Nullable List<String> dealers,
                @Nullable Duration quoteWindow
        ) {

            /// Canonical constructor — must be `@ConstructorBinding` per the
            /// `feedback_record_constructor_binding.md` auto-memory: any
            /// properties record with multiple constructors silently binds
            /// nested fields to null without it.
            @ConstructorBinding
            public RfqInstrumentConfig {}

            /// Legacy constructor preserving the pre-T-0012 single-arg shape
            /// so existing call sites and tests don't break. Defaults
            /// `quoteWindow` to null (no per-instrument override).
            ///
            /// @param dealersArg CompIDs of dealers eligible for this instrument
            public RfqInstrumentConfig(final @Nullable List<String> dealersArg) {
                this(dealersArg, null);
            }
        }
    }
}
