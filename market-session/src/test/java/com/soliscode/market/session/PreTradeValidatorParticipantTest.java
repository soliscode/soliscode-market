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

import com.soliscode.market.api.Firm;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.refdata.InMemoryMembershipService;

import static org.assertj.core.api.Assertions.assertThat;

/// AC-PT-36 through AC-PT-41: firm suspension (A-1) and symbol authorization
/// (A-2). As of Feature 031 Phase 3b suspension is firm-scoped via
/// `MembershipService.suspendFirm(firmId)` rather than CompID-keyed.
@Tag("unit")
class PreTradeValidatorParticipantTest {

    private static final int FIRM_ID = 1;

    private SessionRegistry sessionRegistry;
    private InMemoryMembershipService membershipService;
    private PreTradeValidator validator;

    @BeforeEach
    @SuppressWarnings("NullAway")
    void setUp() {
        InMemoryInstrumentService instrumentService = new InMemoryInstrumentService();
        instrumentService.applyInstrumentCreated(
                new Instrument(1, "AAPL", 100, 0, 0, 1, 0, TradingMode.ORDER, 0, 0, false, null, 0, 0,
                        false, false, "DEFAULT", 0, 0),
                Principal.SYSTEM);
        instrumentService.applyInstrumentCreated(
                new Instrument(2, "MSFT", 100, 0, 0, 1, 0, TradingMode.ORDER, 0, 0, false, null, 0, 0,
                        false, false, "DEFAULT", 0, 0),
                Principal.SYSTEM);

        sessionRegistry = new SessionRegistry();
        membershipService = new InMemoryMembershipService();
        membershipService.applyFirmCreated(
                new Firm(FIRM_ID, "firm1", false, false, 0L, 0L),
                Principal.SYSTEM);
        MarketStateManager marketStateManager = new MarketStateManager();
        marketStateManager.open();
        SessionTradingStateCache tradingStateCache = new SessionTradingStateCache();
        tradingStateCache.setState(1, TradingState.CONTINUOUS);
        tradingStateCache.setState(2, TradingState.CONTINUOUS);

        validator = new PreTradeValidator(
                instrumentService, new LastTradePriceCache(16), new BestPriceCache(16),
                marketStateManager, tradingStateCache, sessionRegistry,
                new KillSwitchRegistry(), membershipService,
                new RateLimitChecker(MessageWeightTable.allOnes(), RateLimitSettings.withDefaults(true)),
                60_000L, 5_000L, 10_000);
    }

    private void suspendFirm() {
        membershipService.applyFirmSuspended(
                new Firm(FIRM_ID, "firm1", false, true, 0L, 1L),
                Principal.SYSTEM, "test suspension");
    }

    private void registerSession(final String sender, final Set<Integer> allowedInstruments) {
        sessionRegistry.register(new SessionRegistry.SessionInfo(
                sender, "TARGET", FIRM_ID, SessionRegistry.SessionType.ORDER_ENTRY,
                allowedInstruments, true));
        sessionRegistry.bindSessionId(1, Objects.requireNonNull(sessionRegistry.get(sender, "TARGET")));
    }

    private OrderContext ctx(final int instrumentId) {
        return new OrderContext(
                (1L << 48) | 1L, "ORD-001", instrumentId, 1,
                0, 0, 0, 10000L, 100L, 0L, 0L, 0, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
    }

    private @Nullable String validate(final OrderContext ctx, final String msgType) {
        return validator.validate(ctx, ctx.instrumentId(), null, msgType, FIRM_ID, "SENDER", 0,
                System.currentTimeMillis());
    }

    // AC-PT-36
    @Test
    @DisplayName("should reject new order when firm is suspended")
    void shouldRejectNewOrderWhenFirmIsSuspended() {
        registerSession("SENDER", Set.of());
        suspendFirm();
        String result = validate(ctx(1), "D");
        assertThat(result).contains("suspended");
    }

    // AC-PT-37
    @Test
    @DisplayName("should accept cancel when firm is suspended")
    void shouldAcceptCancelWhenFirmIsSuspended() {
        registerSession("SENDER", Set.of());
        suspendFirm();
        assertThat(validate(ctx(1), "F")).isNull();
    }

    // AC-PT-38
    @Test
    @DisplayName("should accept new order when firm is not suspended")
    void shouldAcceptNewOrderWhenFirmIsNotSuspended() {
        registerSession("SENDER", Set.of());
        assertThat(validate(ctx(1), "D")).isNull();
    }

    // AC-PT-39
    @Test
    @DisplayName("should reject new order when symbol not in authorization list")
    void shouldRejectNewOrderWhenSymbolNotInAuthorizationList() {
        // only MSFT allowed
        registerSession("SENDER", Set.of(2));
        // trying AAPL (id=1)
        String result = validate(ctx(1), "D");
        assertThat(result).contains("not authorized");
    }

    // AC-PT-40
    @Test
    @DisplayName("should accept new order when symbol in authorization list")
    void shouldAcceptNewOrderWhenSymbolInAuthorizationList() {
        // AAPL allowed
        registerSession("SENDER", Set.of(1));
        assertThat(validate(ctx(1), "D")).isNull();
    }

    // AC-PT-41
    @Test
    @DisplayName("should accept all symbols when no authorization list configured")
    void shouldAcceptAllSymbolsWhenNoAuthorizationListConfigured() {
        // empty = all instruments allowed
        registerSession("SENDER", Set.of());
        assertThat(validate(ctx(1), "D")).isNull();
        assertThat(validate(ctx(2), "D")).isNull();
    }

    @Test
    @DisplayName("should accept cancel for unauthorized symbol")
    void shouldAcceptCancelForUnauthorizedSymbol() {
        // only MSFT
        registerSession("SENDER", Set.of(2));
        // cancel for AAPL = OK
        assertThat(validate(ctx(1), "F")).isNull();
    }

    @Test
    @DisplayName("should reject cancel replace when firm suspended")
    void shouldRejectCancelReplaceWhenFirmSuspended() {
        registerSession("SENDER", Set.of());
        suspendFirm();
        String result = validate(ctx(1), "G");
        assertThat(result).contains("suspended");
    }
}
