/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.EffectiveConfigLookup;
import com.soliscode.market.api.GroupableField;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.NotionalBasis;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.PriceBasis;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.Side;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.refdata.InMemoryMembershipService;
import com.soliscode.market.refdata.InMemorySystemConfigService;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0289: the notional limits count each order on its instrument's price basis and contract
/// multiplier, in currency × 10,000; a market order counts at its reference price; a notional too
/// large to hold is refused, never wrapped.
@Tag("unit")
class PreTradeValidatorNotionalTest {

    private static final long DOLLAR = 10_000L;
    /// Instrument 1 is per unit; instrument 2 is a Treasury, percent of par.
    private static final int EQUITY = 1;
    private static final int TREASURY = 2;
    private static final int FIRM = 10;

    private final LastTradePriceCache lastTrade = new LastTradePriceCache(16);
    private final BestPriceCache bestPrices = new BestPriceCache(16);
    private final DailyVolumeStore dailyVolumeStore = new DailyVolumeStore();
    @SuppressWarnings("NullAway")
    private InMemoryInstrumentService instrumentService;

    @BeforeEach
    void setUp() {
        instrumentService = new InMemoryInstrumentService();
        for (final int id : new int[] {EQUITY, TREASURY}) {
            instrumentService.applyInstrumentCreated(
                    new Instrument(id, id == EQUITY ? "AAPL" : "UST10Y", 1, 0, 0, 1, 0, TradingMode.ORDER,
                            0, 0, false, null, 0, 0, false, false, "DEFAULT", 0, 0),
                    Principal.SYSTEM);
        }
    }

    // ------------------------------------------------------------- basis

    @Test
    @DisplayName("a treasury order of one million face at 99 point 5 counts as 995 thousand")
    void aTreasuryOrderOfOneMillionFaceAt99Point5CountsAs995Thousand() {
        PreTradeValidator v = validator(limits(-1, -1, 995_000 * DOLLAR));
        assertThat(validate(v, limit(TREASURY, Side.BUY, px("99.5"), 1_000_000))).isNull();
        assertThat(validate(v, limit(TREASURY, Side.BUY, px("99.50001"), 1_000_000)))
                .as("$995,000.10, over the $995,000 cap").isEqualTo(PreTradeValidator.ORDER_NOTIONAL_EXCEEDED);
        assertThat(validate(v, limit(EQUITY, Side.BUY, px("99.5"), 1_000_000)))
                .as("the same order per unit is $99.5m").isEqualTo(PreTradeValidator.ORDER_NOTIONAL_EXCEEDED);
    }

    @Test
    @DisplayName("the daily notional counts on the basis too")
    void theDailyNotionalCountsOnTheBasisToo() {
        PreTradeValidator v = validator(limits(2_000_000 * DOLLAR, -1, -1));
        dailyVolumeStore.onFill(1, TREASURY, 1_000_000, 995_000 * DOLLAR);
        assertThat(validate(v, limit(TREASURY, Side.BUY, px("100"), 1_000_000))).as("$995k + $1m").isNull();
        assertThat(validate(v, limit(TREASURY, Side.BUY, px("100"), 1_010_000)))
                .as("$995k + $1.01m").isEqualTo(PreTradeValidator.DAILY_VOLUME_EXCEEDED);
    }

    @Test
    @DisplayName("a notional too large to hold is refused not wrapped past the limit")
    void aNotionalTooLargeToHoldIsRefusedNotWrappedPastTheLimit() {
        PreTradeValidator v = validator(limits(-1, -1, 1_000_000 * DOLLAR));
        // 9.2e13 at a price of 10,000 overflows a long; wrapped, it could have passed the cap.
        assertThat(validate(v, limit(EQUITY, Side.BUY, px("10000"), 92_233_720_368_547L)))
                .isEqualTo(PreTradeValidator.ORDER_NOTIONAL_EXCEEDED);
    }

    // ------------------------------------------------------- market orders

    @Test
    @DisplayName("a market buy is counted at the best ask and refused by the order cap")
    void aMarketBuyIsCountedAtTheBestAskAndRefusedByTheOrderCap() {
        PreTradeValidator v = validator(limits(-1, -1, 10_000 * DOLLAR));
        bestPrices.update(EQUITY, px("99"), px("101"));          // 99 / 101
        assertThat(validate(v, market(EQUITY, Side.BUY, 100))).as("100 × 101 = $10,100")
                .isEqualTo(PreTradeValidator.ORDER_NOTIONAL_EXCEEDED);
        assertThat(validate(v, market(EQUITY, Side.BUY, 99))).as("99 × 101 = $9,999").isNull();
    }

    @Test
    @DisplayName("a market sell is counted at the best bid")
    void aMarketSellIsCountedAtTheBestBid() {
        PreTradeValidator v = validator(limits(-1, -1, 10_000 * DOLLAR));
        bestPrices.update(EQUITY, px("99"), px("101"));
        assertThat(validate(v, market(EQUITY, Side.SELL, 101))).as("101 × 99 = $9,999").isNull();
        assertThat(validate(v, market(EQUITY, Side.SELL, 102))).as("102 × 99 = $10,098")
                .isEqualTo(PreTradeValidator.ORDER_NOTIONAL_EXCEEDED);
    }

    @Test
    @DisplayName("a market order falls back to the last trade")
    void aMarketOrderFallsBackToTheLastTrade() {
        PreTradeValidator v = validator(limits(-1, -1, 10_000 * DOLLAR));
        lastTrade.updateClob(EQUITY, px("100"));                // 100
        assertThat(validate(v, market(EQUITY, Side.BUY, 101))).isEqualTo(PreTradeValidator.ORDER_NOTIONAL_EXCEEDED);
        assertThat(validate(v, market(EQUITY, Side.SELL, 100))).isNull();
    }

    @Test
    @DisplayName("a market buy is counted at the collars upper bound when the collar is on")
    void aMarketBuyIsCountedAtTheCollarsUpperBoundWhenTheCollarIsOn() {
        PreTradeValidator v = validator(limits(-1, -1, 10_000 * DOLLAR));
        v.setMarketOrderCollar(collar(500, true));               // 5% over the last trade
        lastTrade.updateClob(EQUITY, px("100"));                // 100 → bound 105
        bestPrices.update(EQUITY, px("99"), px("101"));
        assertThat(validate(v, market(EQUITY, Side.BUY, 96))).as("96 × 105 = $10,080")
                .isEqualTo(PreTradeValidator.ORDER_NOTIONAL_EXCEEDED);
        assertThat(validate(v, market(EQUITY, Side.BUY, 95))).as("95 × 105 = $9,975").isNull();
        assertThat(v.marketReferencePrice(EQUITY, Side.SELL.wireValue())).as("a sell: the best bid")
                .isEqualTo(px("99"));
    }

    @Test
    @DisplayName("a market order with no reference price is refused while a notional limit applies")
    void aMarketOrderWithNoReferencePriceIsRefusedWhileANotionalLimitApplies() {
        assertThat(validate(validator(limits(-1, -1, 10_000 * DOLLAR)), market(EQUITY, Side.BUY, 1)))
                .isEqualTo(PreTradeValidator.MARKET_ORDER_NO_REFERENCE_PRICE);
        assertThat(validate(validator(limits(10_000 * DOLLAR, -1, -1)), market(EQUITY, Side.BUY, 1)))
                .isEqualTo(PreTradeValidator.MARKET_ORDER_NO_REFERENCE_PRICE);
        assertThat(validate(validator(limits(-1, 10_000 * DOLLAR, -1)), market(EQUITY, Side.BUY, 1)))
                .isEqualTo(PreTradeValidator.MARKET_ORDER_NO_REFERENCE_PRICE);
        assertThat(validate(validator(limits(-1, -1, -1)), market(EQUITY, Side.BUY, 1)))
                .as("no notional limit: nothing to judge").isNull();
        assertThat(ValidationCauses.infer(PreTradeValidator.MARKET_ORDER_NO_REFERENCE_PRICE))
                .as("OrdRejReason 3").isEqualTo(com.soliscode.market.api.RejectCause.EXCEEDS_LIMIT);
    }

    @Test
    @DisplayName("with no reference MAX PRICE counts at the instruments max price and refuses when there is none")
    void withNoReferenceMaxPriceCountsAtTheInstrumentsMaxPriceAndRefusesWhenThereIsNone() {
        // AAPL gets a max price of 200; UST10Y has none.
        instrumentService.applyInstrumentCreated(
                new Instrument(EQUITY, "AAPL", 1, 0, px("200"), 1, 0, TradingMode.ORDER,
                        0, 0, false, null, 0, 0, false, false, "DEFAULT", 0, 0),
                Principal.SYSTEM);
        PreTradeValidator v = validator(limits(-1, -1, 10_000 * DOLLAR));
        v.setMarketOrderNoReference(MarketOrderNoReference.MAX_PRICE);
        assertThat(validate(v, market(EQUITY, Side.BUY, 50))).as("50 × 200 = $10,000").isNull();
        assertThat(validate(v, market(EQUITY, Side.BUY, 51))).as("51 × 200 = $10,200")
                .isEqualTo(PreTradeValidator.ORDER_NOTIONAL_EXCEEDED);
        assertThat(validate(v, market(TREASURY, Side.BUY, 1))).as("no max price")
                .isEqualTo(PreTradeValidator.MARKET_ORDER_NO_REFERENCE_PRICE);
    }

    @Test
    @DisplayName("with no reference ALLOW counts it as zero")
    void withNoReferenceALLOWCountsItAsZero() {
        PreTradeValidator v = validator(limits(1 * DOLLAR, 1 * DOLLAR, 1 * DOLLAR));
        v.setMarketOrderNoReference(MarketOrderNoReference.ALLOW);
        assertThat(validate(v, market(EQUITY, Side.BUY, 1_000_000))).isNull();
    }

    @Test
    @DisplayName("the no reference rule applies only when there is no reference price")
    void theNoReferenceRuleAppliesOnlyWhenThereIsNoReferencePrice() {
        PreTradeValidator v = validator(limits(-1, -1, 10_000 * DOLLAR));
        v.setMarketOrderNoReference(MarketOrderNoReference.ALLOW);
        bestPrices.update(EQUITY, px("99"), px("101"));
        assertThat(validate(v, market(EQUITY, Side.BUY, 100))).as("counted at the best ask, 101")
                .isEqualTo(PreTradeValidator.ORDER_NOTIONAL_EXCEEDED);
    }

    // --------------------------------------------------------------- helpers

    /// Daily notional, open exposure and order notional caps (-1 = none).
    private static RiskConfig limits(final long maxDailyNotional, final long maxOpenExposure,
            final long maxOrderNotional) {
        return new RiskConfig(-1, -1, -1, -1, maxDailyNotional, maxOpenExposure, -1, maxOrderNotional);
    }

    private PreTradeValidator validator(final RiskConfig risk) {
        MarketStateManager msm = new MarketStateManager();
        msm.open();
        SessionTradingStateCache states = new SessionTradingStateCache();
        states.setState(EQUITY, TradingState.CONTINUOUS);
        states.setState(TREASURY, TradingState.CONTINUOUS);
        SessionRegistry sessions = new SessionRegistry();
        sessions.register(new SessionRegistry.SessionInfo(
                "SENDER", "TARGET", 0, SessionRegistry.SessionType.ORDER_ENTRY, Set.of(), true));
        sessions.bindSessionId(1, Objects.requireNonNull(sessions.get("SENDER", "TARGET")));
        InMemorySystemConfigService config = new InMemorySystemConfigService();
        for (final LimitType type : LimitType.values()) {
            config.applyReplayed(Objects.requireNonNull(RiskKeys.BY_LIMIT_TYPE.get(type)), risk.limitFor(type));
        }
        PreTradeValidator v = new PreTradeValidator(
                instrumentService, lastTrade, bestPrices, msm, states, sessions, new KillSwitchRegistry(),
                new InMemoryMembershipService(),
                new RateLimitChecker(MessageWeightTable.allOnes(), RateLimitSettings.withDefaults(true)),
                new PositionStore(), dailyVolumeStore, new OpenOrderTrackers(-1),
                new FirmOpenOrderTracker(Map.of(FIRM, -1L)), new LimitResolver(config),
                Long.MAX_VALUE, Long.MAX_VALUE, Integer.MAX_VALUE);
        v.setNotionalBasisLookup(new EffectiveConfigLookup() {
            @Override
            public <T> @Nullable T effectiveValue(final int instrumentId, final GroupableField<T> field) {
                return null;
            }

            @Override
            public NotionalBasis notionalBasis(final int instrumentId) {
                return instrumentId == TREASURY
                        ? new NotionalBasis(PriceBasis.PERCENT_OF_PAR, 1L) : NotionalBasis.DEFAULT;
            }
        });
        return v;
    }

    private static MarketOrderCollar collar(final int widthBps, final boolean lastTradeFirst) {
        return new MarketOrderCollar() {
            @Override
            public int widthBps() {
                return widthBps;
            }

            @Override
            public boolean referenceIsLastTrade() {
                return lastTradeFirst;
            }
        };
    }

    private static long px(final String decimal) {
        return PriceScale.parse(decimal);
    }

    private static OrderContext limit(final int instrumentId, final Side side, final long price, final long qty) {
        return order(instrumentId, side, OrderType.LIMIT.wireValue(), 0, price, qty);
    }

    private static OrderContext market(final int instrumentId, final Side side, final long qty) {
        return order(instrumentId, side, OrderType.MARKET.wireValue(), 3, 0L, qty);
    }

    private static OrderContext order(final int instrumentId, final Side side, final int orderType, final int tif,
            final long price, final long qty) {
        return new OrderContext((1L << 48) | 1L, "ORD-289", instrumentId, 1, side.wireValue(), orderType, tif,
                price, qty, 0L, 0L, 1, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
    }

    private static @Nullable String validate(final PreTradeValidator v, final OrderContext ctx) {
        return v.validate(ctx, ctx.instrumentId(), null, "D", 0, "SENDER", 0, System.currentTimeMillis());
    }
}
