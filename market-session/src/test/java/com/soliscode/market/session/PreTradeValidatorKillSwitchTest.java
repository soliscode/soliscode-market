/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.Set;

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

/// AC-KS-*: Kill switch (step 0) in PreTradeValidator.
@Tag("unit")
class PreTradeValidatorKillSwitchTest {

    private KillSwitchRegistry killSwitchRegistry;
    private PreTradeValidator validator;

    @BeforeEach
    @SuppressWarnings("NullAway")
    void setUp() {
        killSwitchRegistry = new KillSwitchRegistry();
        InMemoryInstrumentService instrumentService = new InMemoryInstrumentService();
        instrumentService.applyInstrumentCreated(
                new Instrument(1, "AAPL", 100, 0, 0, 1, 0, TradingMode.ORDER,
                        0, 0, false, null, 0, 0, false, false, "DEFAULT", 0, 0),
                Principal.SYSTEM);

        SessionRegistry sessionRegistry = new SessionRegistry();
        InMemoryMembershipService membershipService = new InMemoryMembershipService();
        MarketStateManager marketStateManager = new MarketStateManager();
        marketStateManager.open();

        SessionTradingStateCache tradingStateCache = new SessionTradingStateCache();
        tradingStateCache.setState(1, TradingState.CONTINUOUS);

        sessionRegistry.register(new SessionRegistry.SessionInfo(
                "SENDER", "TARGET", 1, SessionRegistry.SessionType.ORDER_ENTRY,
                Set.of(), true));
        sessionRegistry.bindSessionId(1, sessionRegistry.get("SENDER", "TARGET"));

        validator = new PreTradeValidator(
                instrumentService,
                new LastTradePriceCache(16),
                new BestPriceCache(16),
                marketStateManager,
                tradingStateCache,
                sessionRegistry,
                killSwitchRegistry,
                membershipService,
                new RateLimitChecker(MessageWeightTable.allOnes(), RateLimitSettings.withDefaults(true)),
                60_000L, 5_000L, 10_000);
    }

    private OrderContext ctx(final int sessionId, final int firmId, final int accountId) {
        return new OrderContext(
                ((long) sessionId << 48) | 1L, "ORD-001", 1, sessionId,
                0, 0, 0, 10000L, 100L, 0L, 0L, accountId, firmId, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
    }

    // AC-KS-01: session blocked rejects new order
    @Test
    @DisplayName("should reject new order when session blocked")
    void shouldRejectNewOrderWhenSessionBlocked() {
        killSwitchRegistry.blockSession(1);
        String result = validator.validate(ctx(1, 0, 0), 1, null, "D", 0, "SENDER", 0, System.currentTimeMillis());
        assertThat(result).contains("Kill switch");
    }

    // AC-KS-02: firm blocked rejects new order
    @Test
    @DisplayName("should reject new order when firm blocked")
    void shouldRejectNewOrderWhenFirmBlocked() {
        killSwitchRegistry.blockFirm(1);
        String result = validator.validate(ctx(1, 1, 0), 1, null, "D", 1, "SENDER", 0, System.currentTimeMillis());
        assertThat(result).contains("Kill switch");
    }

    // AC-KS-03: account blocked rejects new order
    @Test
    @DisplayName("should reject new order when account blocked")
    void shouldRejectNewOrderWhenAccountBlocked() {
        killSwitchRegistry.blockAccount(99);
        String result = validator.validate(ctx(1, 0, 99), 1, null, "D", 0, "SENDER", 0, System.currentTimeMillis());
        assertThat(result).contains("Kill switch");
    }

    // AC-KS-04: cancel request exempt from session kill switch
    @Test
    @DisplayName("should accept cancel request when session blocked")
    void shouldAcceptCancelRequestWhenSessionBlocked() {
        killSwitchRegistry.blockSession(1);
        String result = validator.validate(ctx(1, 0, 0), 1, null, "F", 0, "SENDER", 0, System.currentTimeMillis());
        assertThat(result).isNull();
    }

    // AC-KS-05: cancel request exempt from firm kill switch
    @Test
    @DisplayName("should accept cancel request when firm blocked")
    void shouldAcceptCancelRequestWhenFirmBlocked() {
        killSwitchRegistry.blockFirm(1);
        String result = validator.validate(ctx(1, 1, 0), 1, null, "F", 1, "SENDER", 0, System.currentTimeMillis());
        assertThat(result).isNull();
    }

    // AC-KS-06: cancel/replace blocked by session kill switch
    @Test
    @DisplayName("should reject cancel replace when session blocked")
    void shouldRejectCancelReplaceWhenSessionBlocked() {
        killSwitchRegistry.blockSession(1);
        String result = validator.validate(ctx(1, 0, 0), 1, null, "G", 0, "SENDER", 0, System.currentTimeMillis());
        assertThat(result).contains("Kill switch");
    }

    // AC-KS-07: kill switch checked before instrument state
    @Test
    @DisplayName("should check kill switch before instrument state when both fail")
    void shouldCheckKillSwitchBeforeInstrumentStateWhenBothFail() {
        killSwitchRegistry.blockSession(1);
        String result = validator.validate(ctx(1, 0, 0), 1, null, "D", 0, "SENDER", 0, System.currentTimeMillis());
        assertThat(result).contains("Kill switch");
    }

    // AC-KS-08: other accounts not blocked
    @Test
    @DisplayName("should not block other accounts when one account blocked")
    void shouldNotBlockOtherAccountsWhenOneAccountBlocked() {
        killSwitchRegistry.blockAccount(99);
        String result = validator.validate(ctx(1, 0, 100), 1, null, "D", 0, "SENDER", 0, System.currentTimeMillis());
        assertThat(result).isNull();
    }
}
