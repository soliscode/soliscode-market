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

/// AC-PT-11 through AC-PT-14: quantity rules Q-1 through Q-5.
@Tag("unit")
class PreTradeValidatorQuantityTest {

    private InMemoryInstrumentService instrumentService;
    private PreTradeValidator validator;

    @BeforeEach
    void setUp() {
        instrumentService = new InMemoryInstrumentService();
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
                instrumentService, new LastTradePriceCache(16), new BestPriceCache(16),
                marketStateManager, tradingStateCache, sessionRegistry,
                new KillSwitchRegistry(),
                new InMemoryMembershipService(),
                new RateLimitChecker(MessageWeightTable.allOnes(), RateLimitSettings.withDefaults(true)),
                60_000L, 5_000L, 10_000);
    }

    private void registerInstrument(final long minQty, final long maxQty, final long lotSize,
                                    final long minDisplayQty) {
        instrumentService.applyInstrumentCreated(
                new Instrument(1, "AAPL", 100, 0, 0, lotSize == 0 ? 1 : lotSize, 0, TradingMode.ORDER,
                        minQty, maxQty, false, null, 0, minDisplayQty, false, false, "DEFAULT", 0, 0),
                Principal.SYSTEM);
    }

    private OrderContext order(final long qty, final long minQuantity, final long displayQty) {
        return new OrderContext(
                (1L << 48) | 1L, "ORD-001", 1, 1,
                Side.BUY.wireValue(), OrderType.LIMIT.wireValue(), 0,
                10000L, qty, displayQty, minQuantity, 0, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
    }

    private @Nullable String validate(final OrderContext ctx) {
        return validator.validate(ctx, 1, null, "D", 0, "SENDER", 0, System.currentTimeMillis());
    }

    // AC-PT-11: Q-1 min qty
    @Test
    @DisplayName("should reject when quantity below min qty")
    void shouldRejectWhenQuantityBelowMinQty() {
        registerInstrument(10, 1000, 0, 0);
        String result = validate(order(5, 0, 0));
        assertThat(result).contains("below minimum");
    }

    // AC-PT-12: Q-2 max qty
    @Test
    @DisplayName("should reject when quantity above max qty")
    void shouldRejectWhenQuantityAboveMaxQty() {
        registerInstrument(0, 1000, 0, 0);
        String result = validate(order(2000, 0, 0));
        assertThat(result).contains("above maximum");
    }

    // AC-PT-13: Q-3 lot size
    @Test
    @DisplayName("should reject when quantity not multiple of lot size")
    void shouldRejectWhenQuantityNotMultipleOfLotSize() {
        registerInstrument(0, 0, 10, 0);
        String result = validate(order(15, 0, 0));
        assertThat(result).contains("lot size");
    }

    // AC-PT-14: boundary
    @Test
    @DisplayName("should accept when quantity equals min qty")
    void shouldAcceptWhenQuantityEqualsMinQty() {
        registerInstrument(100, 1000, 0, 0);
        assertThat(validate(order(100, 0, 0))).isNull();
    }

    @Test
    @DisplayName("should accept when quantity equals max qty")
    void shouldAcceptWhenQuantityEqualsMaxQty() {
        registerInstrument(0, 1000, 0, 0);
        assertThat(validate(order(1000, 0, 0))).isNull();
    }

    // Q-4: MinQty validation
    @Test
    @DisplayName("should reject when min qty exceeds order qty")
    void shouldRejectWhenMinQtyExceedsOrderQty() {
        registerInstrument(0, 0, 0, 0);
        String result = validate(order(100, 200, 0));
        assertThat(result).contains("MinQty");
    }

    @Test
    @DisplayName("should skip min qty validation when min qty is zero")
    void shouldSkipMinQtyValidationWhenMinQtyIsZero() {
        registerInstrument(0, 0, 0, 0);
        assertThat(validate(order(100, 0, 0))).isNull();
    }

    // Q-5: DisplayQty validation
    @Test
    @DisplayName("should reject when display qty below instrument minimum")
    void shouldRejectWhenDisplayQtyBelowInstrumentMinimum() {
        registerInstrument(0, 0, 0, 50);
        String result = validate(order(100, 0, 10));
        assertThat(result).contains("DisplayQty");
    }

    @Test
    @DisplayName("should skip display qty validation when display qty is zero")
    void shouldSkipDisplayQtyValidationWhenDisplayQtyIsZero() {
        registerInstrument(0, 0, 0, 50);
        assertThat(validate(order(100, 0, 0))).isNull();
    }

    @Test
    @DisplayName("should accept when no qty checks configured")
    void shouldAcceptWhenNoQtyChecksConfigured() {
        registerInstrument(0, 0, 0, 0);
        assertThat(validate(order(12345, 0, 0))).isNull();
    }

    @Test
    @DisplayName("should accept when lot size conformant")
    void shouldAcceptWhenLotSizeConformant() {
        registerInstrument(0, 0, 10, 0);
        assertThat(validate(order(100, 0, 0))).isNull();
    }
}
