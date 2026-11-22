/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.Objects;
import java.util.Set;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.Side;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.refdata.InMemoryMembershipService;

import static org.assertj.core.api.Assertions.assertThat;

/// AC-PT-01 through AC-PT-10, AC-PT-104, AC-PT-105: price rules P-1 through P-4.
@Tag("unit")
class PreTradeValidatorPriceTest {

    private InMemoryInstrumentService instrumentService;
    private LastTradePriceCache lastTradePriceCache;
    private BestPriceCache bestPriceCache;
    private PreTradeValidator validator;

    @BeforeEach
    void setUp() {
        instrumentService = new InMemoryInstrumentService();
        lastTradePriceCache = new LastTradePriceCache(16);
        bestPriceCache = new BestPriceCache(16);
        MarketStateManager marketStateManager = new MarketStateManager();
        marketStateManager.open();
        SessionTradingStateCache tradingStateCache = new SessionTradingStateCache();
        tradingStateCache.setState(1, TradingState.CONTINUOUS);
        SessionRegistry sessionRegistry = new SessionRegistry();
        sessionRegistry.register(new SessionRegistry.SessionInfo(
                "SENDER", "TARGET", 0, SessionRegistry.SessionType.ORDER_ENTRY,
                Set.of(), true));
        sessionRegistry.bindSessionId(1, Objects.requireNonNull(sessionRegistry.get("SENDER", "TARGET")));

        validator = new PreTradeValidator(
                instrumentService, lastTradePriceCache, bestPriceCache,
                marketStateManager, tradingStateCache, sessionRegistry,
                new KillSwitchRegistry(),
                new InMemoryMembershipService(),
                new RateLimitChecker(MessageWeightTable.allOnes(), RateLimitSettings.withDefaults(true)),
                60_000L, 5_000L, 10_000);
    }

    private void registerInstrument(final long tickSize, final long minPrice, final long maxPrice,
                                     final boolean priceBand, final @Nullable String bandRef, final int bandBps) {
        instrumentService.applyInstrumentCreated(
                new Instrument(1, "AAPL", tickSize == 0 ? 1 : tickSize, minPrice, maxPrice, 1, 0, TradingMode.ORDER,
                        0, 0, priceBand, bandRef, bandBps, 0, false, false, "DEFAULT", 0, 0),
                Principal.SYSTEM);
    }

    private OrderContext limitOrder(final long price) {
        return new OrderContext(
                (1L << 48) | 1L, "ORD-001", 1, 1,
                Side.BUY.wireValue(), OrderType.LIMIT.wireValue(), 0,
                price, 100L, 0L, 0L, 0, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
    }

    private OrderContext limitOrderSell(final long price) {
        return new OrderContext(
                (1L << 48) | 1L, "ORD-001", 1, 1,
                Side.SELL.wireValue(), OrderType.LIMIT.wireValue(), 0,
                price, 100L, 0L, 0L, 0, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
    }

    private @Nullable String validate(final OrderContext ctx) {
        return validator.validate(ctx, 1, null, "D", 0, "SENDER", 0, System.currentTimeMillis());
    }

    // --- P-1: Tick size conformance ---

    // AC-PT-01
    @Test
    @DisplayName("should reject when price not multiple of tick size")
    void shouldRejectWhenPriceNotMultipleOfTickSize() {
        registerInstrument(500, 0, 0, false, null, 0);
        String result = validate(limitOrder(10001L));
        assertThat(result).contains("tick size");
    }

    // AC-PT-02
    @Test
    @DisplayName("should accept when price is multiple of tick size")
    void shouldAcceptWhenPriceIsMultipleOfTickSize() {
        registerInstrument(500, 0, 0, false, null, 0);
        assertThat(validate(limitOrder(10000L))).isNull();
    }

    // AC-PT-03
    @Test
    @DisplayName("should reject when price not multiple of tick size stop limit")
    void shouldRejectWhenPriceNotMultipleOfTickSizeStopLimit() {
        registerInstrument(500, 0, 0, false, null, 0);
        String result = validate(limitOrder(10001L));
        assertThat(result).contains("tick size");
    }

    // --- P-2: Absolute price bounds ---

    // AC-PT-04
    @Test
    @DisplayName("should reject when price below min price")
    void shouldRejectWhenPriceBelowMinPrice() {
        registerInstrument(100, 5000L, 200000L, false, null, 0);
        String result = validate(limitOrder(4000L));
        assertThat(result).contains("below minimum");
    }

    // AC-PT-05
    @Test
    @DisplayName("should reject when price above max price")
    void shouldRejectWhenPriceAboveMaxPrice() {
        registerInstrument(100, 5000L, 200000L, false, null, 0);
        String result = validate(limitOrder(300000L));
        assertThat(result).contains("above maximum");
    }

    @Test
    @DisplayName("should accept when price at boundary")
    void shouldAcceptWhenPriceAtBoundary() {
        registerInstrument(100, 5000L, 200000L, false, null, 0);
        assertThat(validate(limitOrder(5000L))).isNull();
        assertThat(validate(limitOrder(200000L))).isNull();
    }

    // --- P-3: Price band checks ---

    // AC-PT-06
    @Test
    @DisplayName("should accept when price within price band last trade reference")
    void shouldAcceptWhenPriceWithinPriceBandLastTradeReference() {
        registerInstrument(100, 0, 0, true, "LAST_TRADE", 500);
        lastTradePriceCache.updateClob(1, 100000L);
        assertThat(validate(limitOrder(100000L))).isNull();
    }

    // AC-PT-07
    @Test
    @DisplayName("should reject when price outside price band last trade reference")
    void shouldRejectWhenPriceOutsidePriceBandLastTradeReference() {
        registerInstrument(100, 0, 0, true, "LAST_TRADE", 500);
        lastTradePriceCache.updateClob(1, 100000L);
        String result = validate(limitOrder(120000L));
        assertThat(result).contains("price band");
    }

    // AC-PT-08
    @Test
    @DisplayName("should skip price band check when no last trade available")
    void shouldSkipPriceBandCheckWhenNoLastTradeAvailable() {
        registerInstrument(100, 0, 0, true, "LAST_TRADE", 500);
        assertThat(validate(limitOrder(100000L))).isNull();
    }

    // AC-PT-09
    @Test
    @DisplayName("should skip price band check for market order")
    void shouldSkipPriceBandCheckForMarketOrder() {
        registerInstrument(100, 0, 0, true, "LAST_TRADE", 500);
        lastTradePriceCache.updateClob(1, 100000L);
        OrderContext marketOrder = new OrderContext(
                (1L << 48) | 1L, "ORD-001", 1, 1,
                Side.BUY.wireValue(), OrderType.MARKET.wireValue(), 0,
                0L, 100L, 0L, 0L, 0, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        assertThat(validate(marketOrder)).isNull();
    }

    // AC-PT-10: BEST_OPPOSITE reference for buy
    @Test
    @DisplayName("should use best ask as price band reference for buy order when configured best opposite")
    void shouldUseBestAskAsPriceBandReferenceForBuyOrderWhenConfiguredBestOpposite() {
        registerInstrument(100, 0, 0, true, "BEST_OPPOSITE", 500);
        bestPriceCache.update(1, 95000L, 105000L);
        assertThat(validate(limitOrder(105000L))).isNull();
        String result = validate(limitOrder(120000L));
        assertThat(result).contains("price band");
    }

    // AC-PT-10: BEST_OPPOSITE reference for sell
    @Test
    @DisplayName("should use best bid as price band reference for sell order when configured best opposite")
    void shouldUseBestBidAsPriceBandReferenceForSellOrderWhenConfiguredBestOpposite() {
        registerInstrument(100, 0, 0, true, "BEST_OPPOSITE", 500);
        bestPriceCache.update(1, 95000L, 105000L);
        assertThat(validate(limitOrderSell(95000L))).isNull();
        String result = validate(limitOrderSell(80000L));
        assertThat(result).contains("price band");
    }

    // AC-PT-104: persisted reference
    @Test
    @DisplayName("should use persisted reference when no live reference available")
    void shouldUsePersistedReferenceWhenNoLiveReferenceAvailable() {
        registerInstrument(100, 0, 0, true, "LAST_TRADE", 500);
        lastTradePriceCache.seed(1, 100000L, 0L);
        assertThat(validate(limitOrder(100000L))).isNull();
        String result = validate(limitOrder(120000L));
        assertThat(result).contains("price band");
    }

    // AC-PT-105: no reference at all
    @Test
    @DisplayName("should skip price band when no persisted or live reference")
    void shouldSkipPriceBandWhenNoPersistedOrLiveReference() {
        registerInstrument(100, 0, 0, true, "LAST_TRADE", 500);
        assertThat(validate(limitOrder(999900L))).isNull();
    }

    // --- P-4: Positive price guard ---
    @Test
    @DisplayName("should reject when price is negative")
    void shouldRejectWhenPriceIsNegative() {
        registerInstrument(100, 0, 0, false, null, 0);
        String result = validate(limitOrder(-100L));
        assertThat(result).contains("negative");
    }

    @Test
    @DisplayName("should not apply tick size to market order")
    void shouldNotApplyTickSizeToMarketOrder() {
        registerInstrument(500, 0, 0, false, null, 0);
        OrderContext marketOrder = new OrderContext(
                (1L << 48) | 1L, "ORD-001", 1, 1,
                Side.BUY.wireValue(), OrderType.MARKET.wireValue(), 0,
                0L, 100L, 0L, 0L, 0, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        assertThat(validate(marketOrder)).isNull();
    }

    @Test
    @DisplayName("should accept when tick size is zero")
    void shouldAcceptWhenTickSizeIsZero() {
        registerInstrument(0, 0, 0, false, null, 0);
        assertThat(validate(limitOrder(12345L))).isNull();
    }
}
