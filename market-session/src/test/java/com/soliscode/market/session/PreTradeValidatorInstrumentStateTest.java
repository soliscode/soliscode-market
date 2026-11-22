/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.Set;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.refdata.InMemoryMembershipService;

import static org.assertj.core.api.Assertions.assertThat;

/// AC-PT-29 through AC-PT-35, AC-PT-99 through AC-PT-103: I-1, I-2, TM-1.
@Tag("unit")
class PreTradeValidatorInstrumentStateTest {

    private InMemoryInstrumentService instrumentService;
    private SessionTradingStateCache tradingStateCache;
    private PreTradeValidator validator;

    @BeforeEach
    @SuppressWarnings("NullAway")
    void setUp() {
        instrumentService = new InMemoryInstrumentService();
        tradingStateCache = new SessionTradingStateCache();
        MarketStateManager marketStateManager = new MarketStateManager();
        marketStateManager.open();
        SessionRegistry sessionRegistry = new SessionRegistry();
        sessionRegistry.register(new SessionRegistry.SessionInfo(
                "SENDER", "TARGET", 0, SessionRegistry.SessionType.ORDER_ENTRY,
                Set.of(), true));
        sessionRegistry.bindSessionId(1, sessionRegistry.get("SENDER", "TARGET"));

        validator = new PreTradeValidator(
                instrumentService, new LastTradePriceCache(16), new BestPriceCache(16),
                marketStateManager, tradingStateCache, sessionRegistry,
                new KillSwitchRegistry(),
                new InMemoryMembershipService(),
                new RateLimitChecker(MessageWeightTable.allOnes(), RateLimitSettings.withDefaults(true)),
                60_000L, 5_000L, 10_000);
    }

    @SuppressWarnings("NullAway")
    private void registerInstrument(final @Nullable TradingMode mode) {
        instrumentService.applyInstrumentCreated(
                new Instrument(1, "AAPL", 100, 0, 0, 1, 0,
                        mode == null ? TradingMode.ORDER : mode,
                        0, 0, false, null, 0, 0, false, false, "DEFAULT", 0, 0),
                Principal.SYSTEM);
    }

    @SuppressWarnings("NullAway")
    private OrderContext ctx() {
        return new OrderContext(
                (1L << 48) | 1L, "ORD-001", 1, 1,
                0, 0, 0, 10000L, 100L, 0L, 0L, 0, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
    }

    @SuppressWarnings("NullAway")
    private @Nullable String validate(final String msgType) {
        return validator.validate(ctx(), 1, null, msgType, 0, "SENDER", 0, System.currentTimeMillis());
    }

    // --- I-1: Trading state checks ---

    // AC-PT-29
    @Test
    @DisplayName("should reject new order when instrument halted")
    void shouldRejectNewOrderWhenInstrumentHalted() {
        registerInstrument(null);
        tradingStateCache.setState(1, TradingState.HALTED);
        String result = validate("D");
        assertThat(result).contains("HALTED");
    }

    // AC-PT-30
    @Test
    @DisplayName("should reject new order when instrument suspended")
    void shouldRejectNewOrderWhenInstrumentSuspended() {
        registerInstrument(null);
        tradingStateCache.setState(1, TradingState.SUSPENDED);
        String result = validate("D");
        assertThat(result).contains("SUSPENDED");
    }

    @Test
    @DisplayName("should reject new order when instrument closed")
    void shouldRejectNewOrderWhenInstrumentClosed() {
        registerInstrument(null);
        tradingStateCache.setState(1, TradingState.CLOSED);
        String result = validate("D");
        assertThat(result).contains("CLOSED");
    }

    // AC-PT-31
    @Test
    @DisplayName("should accept new order when instrument continuous")
    void shouldAcceptNewOrderWhenInstrumentContinuous() {
        registerInstrument(null);
        tradingStateCache.setState(1, TradingState.CONTINUOUS);
        assertThat(validate("D")).isNull();
    }

    // AC-PT-32
    @Test
    @DisplayName("should accept cancel when instrument halted")
    void shouldAcceptCancelWhenInstrumentHalted() {
        registerInstrument(null);
        tradingStateCache.setState(1, TradingState.HALTED);
        assertThat(validate("F")).isNull();
    }

    @Test
    @DisplayName("should default to closed when state not in cache")
    void shouldDefaultToClosedWhenStateNotInCache() {
        registerInstrument(null);
        // No state set for instrument 1 => defaults to CLOSED
        String result = validate("D");
        assertThat(result).contains("CLOSED");
    }

    // --- TM-1: Trading mode checks ---

    // AC-PT-99
    @Test
    @DisplayName("should reject new order when instrument trading mode is rfq")
    void shouldRejectNewOrderWhenInstrumentTradingModeIsRfq() {
        registerInstrument(TradingMode.RFQ);
        tradingStateCache.setState(1, TradingState.CONTINUOUS);
        String result = validate("D");
        assertThat(result).contains("trading mode");
    }

    // AC-PT-100
    @Test
    @DisplayName("should reject cancel replace when instrument trading mode is rfq")
    void shouldRejectCancelReplaceWhenInstrumentTradingModeIsRfq() {
        registerInstrument(TradingMode.RFQ);
        tradingStateCache.setState(1, TradingState.CONTINUOUS);
        String result = validate("G");
        assertThat(result).contains("trading mode");
    }

    // AC-PT-101
    @Test
    @DisplayName("should accept cancel when instrument trading mode is rfq")
    void shouldAcceptCancelWhenInstrumentTradingModeIsRfq() {
        registerInstrument(TradingMode.RFQ);
        tradingStateCache.setState(1, TradingState.CONTINUOUS);
        assertThat(validate("F")).isNull();
    }

    // AC-PT-102
    @Test
    @DisplayName("should accept new order when instrument trading mode is order")
    void shouldAcceptNewOrderWhenInstrumentTradingModeIsOrder() {
        registerInstrument(TradingMode.ORDER);
        tradingStateCache.setState(1, TradingState.CONTINUOUS);
        assertThat(validate("D")).isNull();
    }

    // AC-PT-103
    @Test
    @DisplayName("should accept new order when instrument trading mode is both")
    void shouldAcceptNewOrderWhenInstrumentTradingModeIsBoth() {
        registerInstrument(TradingMode.BOTH);
        tradingStateCache.setState(1, TradingState.CONTINUOUS);
        assertThat(validate("D")).isNull();
    }
}
