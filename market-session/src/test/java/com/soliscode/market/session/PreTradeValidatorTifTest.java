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
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TimeInForce;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.refdata.InMemoryMembershipService;

import static org.assertj.core.api.Assertions.assertThat;

/// AC-PT-25: TimeInForce validation (step 1).
@Tag("unit")
class PreTradeValidatorTifTest {

    private PreTradeValidator validator;

    @BeforeEach
    void setUp() {
        InMemoryInstrumentService instrumentService = new InMemoryInstrumentService();
        instrumentService.applyInstrumentCreated(
                new Instrument(1, "AAPL", 100, 0, 0, 1, 0, TradingMode.ORDER,
                        0, 0, false, null, 0, 0, false, false, "DEFAULT", 0, 0),
                Principal.SYSTEM);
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

    private OrderContext ctxWithTif(final int tif) {
        return new OrderContext(
                (1L << 48) | 1L, "ORD-001", 1, 1,
                0, 0, tif, 10000L, 100L, 0L, 0L, 0, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
    }

    private @Nullable String validate(final int tif) {
        return validator.validate(ctxWithTif(tif), 1, null, "D", 0, "SENDER", 0, System.currentTimeMillis());
    }

    // AC-PT-25: unsupported TIF
    @Test
    @DisplayName("should reject when time in force is unsupported")
    void shouldRejectWhenTimeInForceIsUnsupported() {
        String result = validate(7);
        assertThat(result).contains("TimeInForce");
    }

    @Test
    @DisplayName("should accept when time in force is day")
    void shouldAcceptWhenTimeInForceIsDay() {
        assertThat(validate(TimeInForce.DAY.wireValue())).isNull();
    }

    @Test
    @DisplayName("should accept when time in force is gtc")
    void shouldAcceptWhenTimeInForceIsGtc() {
        assertThat(validate(TimeInForce.GTC.wireValue())).isNull();
    }

    @Test
    @DisplayName("should accept when time in force is ioc")
    void shouldAcceptWhenTimeInForceIsIoc() {
        assertThat(validate(TimeInForce.IOC.wireValue())).isNull();
    }

    @Test
    @DisplayName("should accept when time in force is fok")
    void shouldAcceptWhenTimeInForceIsFok() {
        assertThat(validate(TimeInForce.FOK.wireValue())).isNull();
    }

    @Test
    @DisplayName("should accept when time in force is gtd")
    void shouldAcceptWhenTimeInForceIsGtd() {
        OrderContext ctx = new OrderContext(
                (1L << 48) | 1L, "ORD-001", 1, 1,
                0, 0, TimeInForce.GTD.wireValue(),
                10000L, 100L, 0L, 0L, 0, 0,
                System.currentTimeMillis() + 86_400_000L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        String result = validator.validate(ctx, 1, null, "D", 0, "SENDER", 0, System.currentTimeMillis());
        assertThat(result).isNull();
    }

    @Test
    @DisplayName("should reject when time in force is sessions")
    void shouldRejectWhenTimeInForceIsSessions() {
        // Wire value 2 was historically the "Sessions" TIF for some FIX dialects;
        // Feature 035 reassigned it to OPG (valid auction TIF). With LIMIT
        // (orderType=0) and TIF=OPG the post-translation coherence check
        // rejects with OrdRejReason=11 ("Incoherent OrdType/TIF combination")
        // before the unsupported-TIF gate runs. The test still verifies that
        // the (LIMIT, 2) pair is rejected — the rejection text just changed
        // shape.
        String result = validate(2);
        assertThat(result).isEqualTo("Incoherent OrdType/TIF combination");
    }
}
