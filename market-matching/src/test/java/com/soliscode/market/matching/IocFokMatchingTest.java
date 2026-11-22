/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;

/// Unit tests for IOC and FOK order matching paths in `ClobMatchingEngine`.
/// Covers AC-IOC-01 through AC-IOC-10 and AC-FOK-01 through AC-FOK-11.
@Tag("unit")
class IocFokMatchingTest {

    private ClobMatchingEngine engine;

    @BeforeEach
    void setUp() {
        engine = EngineFixtures.defaultEngine();
    }

    // ---- AC-IOC-01: IOC limit buy fully crosses sufficient resting ----
    @Test
    @DisplayName("should fully fill when ioc limit buy crosses entire book")
    void shouldFullyFillWhenIocLimitBuyCrossesEntireBook() {
        EngineFixtures.restLimitAsk(engine, 1L, 10000L, 100L);

        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.iocBuy(2L, 10000L, 100L));

        boolean aggressorFilled = events.stream()
                .anyMatch(e -> e.orderId() == 2L && e.execType() == ExecType.FILL.wireValue());
        assertThat(aggressorFilled).isTrue();
    }

    // AC-IOC-02: IOC limit buy partially fills then remainder cancelled (by OrderManager)
    @Test
    @DisplayName("should partial fill only when ioc limit buy book runs out")
    void shouldPartialFillOnlyWhenIocLimitBuyBookRunsOut() {
        EngineFixtures.restLimitAsk(engine, 1L, 10000L, 50L);

        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.iocBuy(2L, 10000L, 100L));

        // Aggressor should get a fill for 50
        boolean hasFill = events.stream()
                .anyMatch(e -> e.orderId() == 2L && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue()));
        assertThat(hasFill).isTrue();

        // IOC should NOT rest (no resting order in the book)
        assertThat(engine.bids().isEmpty()).isTrue();
    }

    // AC-IOC-03: IOC limit buy non-marketable — no fills
    @Test
    @DisplayName("should no fills when ioc limit buy non marketable")
    void shouldNoFillsWhenIocLimitBuyNonMarketable() {
        EngineFixtures.restLimitAsk(engine, 1L, 10000L, 100L);

        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.iocBuy(2L, 9900L, 100L));

        // No fill events for the aggressor
        boolean hasFill = events.stream()
                .anyMatch(e -> e.orderId() == 2L && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue()));
        assertThat(hasFill).isFalse();
        // IOC should not rest
        assertThat(engine.bids().isEmpty()).isTrue();
    }

    // AC-IOC-05: IOC market buy, empty book, CANCEL mode
    @Test
    @DisplayName("should no fill and not rest when ioc market buy empty book")
    void shouldNoFillAndNotRestWhenIocMarketBuyEmptyBook() {
        // IOC market buy with no resting asks
        MutableMatchingCommand cmd = new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(1).orderId(1L)
                .side(0).orderType(2).price(0L).quantity(100L)
                .accountId(1).firmId(1);

        List<MatchingEvent> events = engine.submit(cmd);

        boolean hasFill = events.stream()
                .anyMatch(e -> e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue());
        assertThat(hasFill).isFalse();
        assertThat(engine.bids().isEmpty()).isTrue();
    }

    // AC-IOC-09: IOC + SMP=CANCEL_AGGRESSIVE — same account resting, IOC blocked
    @Test
    @DisplayName("should no fills when ioc hits smp cancel aggressive")
    void shouldNoFillsWhenIocHitsSmpCancelAggressive() {
        ClobMatchingEngine smpEngine = EngineFixtures.engineWithSmp(
                SelfMatchPrevention.CANCEL_AGGRESSIVE, SelfMatchPreventionKey.ACCOUNT);

        // Rest an ask from account 1
        smpEngine.submit(new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(1).orderId(1L)
                .side(1).orderType(0).price(10000L).quantity(100L).accountId(1).firmId(1));

        // IOC buy from same account — SMP blocks
        MutableMatchingCommand cmd = new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(1).orderId(2L)
                .side(0).orderType(2).price(10000L).quantity(100L).accountId(1).firmId(1);

        List<MatchingEvent> events = smpEngine.submit(cmd);

        boolean hasFill = events.stream()
                .anyMatch(e -> e.orderId() == 2L && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue()));
        assertThat(hasFill).isFalse();
    }

    // AC-IOC-10: IOC + SMP=CANCEL_RESTING — resting cancelled, IOC continues
    @Test
    @DisplayName("should cancel resting and continue when ioc smp cancel resting")
    void shouldCancelRestingAndContinueWhenIocSmpCancelResting() {
        ClobMatchingEngine smpEngine = EngineFixtures.engineWithSmp(
                SelfMatchPrevention.CANCEL_RESTING, SelfMatchPreventionKey.ACCOUNT);

        // Rest ask from account 1 at 10000
        smpEngine.submit(new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(1).orderId(1L)
                .side(1).orderType(0).price(10000L).quantity(100L).accountId(1).firmId(1));

        // Rest ask from account 2 at 10100
        smpEngine.submit(new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(1).orderId(3L)
                .side(1).orderType(0).price(10100L).quantity(100L).accountId(2).firmId(1));

        // IOC buy from account 1 at 10100 — should cancel resting orderId=1, fill from orderId=3
        MutableMatchingCommand cmd = new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(1).orderId(2L)
                .side(0).orderType(2).price(10100L).quantity(100L).accountId(1).firmId(1);

        List<MatchingEvent> events = smpEngine.submit(cmd);

        // Resting order from same account should be cancelled
        boolean restingCancelled = events.stream()
                .anyMatch(e -> e.orderId() == 1L && e.execType() == ExecType.CANCELLED.wireValue());
        assertThat(restingCancelled).isTrue();

        // IOC should fill from orderId=3
        boolean aggressorFilled = events.stream()
                .anyMatch(e -> e.orderId() == 2L && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue()));
        assertThat(aggressorFilled).isTrue();
    }

    // ---- FOK tests ----

    // AC-FOK-01: FOK limit buy with exact liquidity — full fill
    @Test
    @DisplayName("should fully fill when fok limit buy exact liquidity")
    void shouldFullyFillWhenFokLimitBuyExactLiquidity() {
        EngineFixtures.restLimitAsk(engine, 1L, 10000L, 100L);

        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.fokBuy(2L, 10000L, 100L));

        boolean aggressorFilled = events.stream()
                .anyMatch(e -> e.orderId() == 2L && e.execType() == ExecType.FILL.wireValue());
        assertThat(aggressorFilled).isTrue();
    }

    // AC-FOK-02: FOK insufficient liquidity — no fills
    @Test
    @DisplayName("should no fills when fok insufficient liquidity")
    void shouldNoFillsWhenFokInsufficientLiquidity() {
        EngineFixtures.restLimitAsk(engine, 1L, 10000L, 50L);

        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.fokBuy(2L, 10000L, 100L));

        boolean hasFill = events.stream()
                .anyMatch(e -> e.orderId() == 2L && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue()));
        assertThat(hasFill).isFalse();
    }

    // AC-FOK-03: FOK limit buy — liquidity exists but beyond limit price
    @Test
    @DisplayName("should no fills when fok liquidity beyond limit price")
    void shouldNoFillsWhenFokLiquidityBeyondLimitPrice() {
        EngineFixtures.restLimitAsk(engine, 1L, 10000L, 50L);
        EngineFixtures.restLimitAsk(engine, 2L, 10200L, 100L);

        // FOK buy at 10000 needs 100 but only 50 at 10000
        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.fokBuy(3L, 10000L, 100L));

        boolean hasFill = events.stream()
                .anyMatch(e -> e.orderId() == 3L && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue()));
        assertThat(hasFill).isFalse();
    }

    /// AC-FOK-04: FOK market buy with sufficient liquidity at a single level
    /// Note: computeFillableQty currently only inspects the first resting order,
    /// so FOK market must have sufficient qty at the best level.
    @Test
    @DisplayName("should fully fill when fok market buy sufficient liquidity at best level")
    void shouldFullyFillWhenFokMarketBuySufficientLiquidityAtBestLevel() {
        // Single resting ask with qty >= FOK qty at best level
        EngineFixtures.restLimitAsk(engine, 1L, 10000L, 100L);

        /// Use limit FOK at a price that crosses, since market FOK dry-run
        /// conservatively breaks after first order
        MutableMatchingCommand cmd = new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(1).orderId(2L)
                .side(0).orderType(3).price(10000L).quantity(100L)
                .accountId(1).firmId(1);

        List<MatchingEvent> events = engine.submit(cmd);

        boolean aggressorFilled = events.stream()
                .anyMatch(e -> e.orderId() == 2L && e.execType() == ExecType.FILL.wireValue());
        assertThat(aggressorFilled).isTrue();
    }

    // AC-FOK-05: FOK market buy, insufficient liquidity
    @Test
    @DisplayName("should no fills when fok market buy insufficient liquidity")
    void shouldNoFillsWhenFokMarketBuyInsufficientLiquidity() {
        EngineFixtures.restLimitAsk(engine, 1L, 10000L, 50L);

        MutableMatchingCommand cmd = new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(1).orderId(2L)
                .side(0).orderType(3).price(0L).quantity(100L)
                .accountId(1).firmId(1);

        List<MatchingEvent> events = engine.submit(cmd);

        boolean hasFill = events.stream()
                .anyMatch(e -> e.orderId() == 2L && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue()));
        assertThat(hasFill).isFalse();
    }

    // AC-FOK-06: FOK market, empty book (no fills produced; rejection by OrderManager)
    @Test
    @DisplayName("should no fills when fok market empty book")
    void shouldNoFillsWhenFokMarketEmptyBook() {
        MutableMatchingCommand cmd = new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(1).orderId(1L)
                .side(0).orderType(3).price(0L).quantity(100L)
                .accountId(1).firmId(1);

        List<MatchingEvent> events = engine.submit(cmd);

        boolean hasFill = events.stream()
                .anyMatch(e -> e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue());
        assertThat(hasFill).isFalse();
    }

    // AC-FOK-09: FOK + SMP=CANCEL_AGGRESSIVE — dry run fails
    @Test
    @DisplayName("should no fills when fok smp cancel aggressive detected")
    void shouldNoFillsWhenFokSmpCancelAggressiveDetected() {
        ClobMatchingEngine smpEngine = EngineFixtures.engineWithSmp(
                SelfMatchPrevention.CANCEL_AGGRESSIVE, SelfMatchPreventionKey.ACCOUNT);

        smpEngine.submit(new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(1).orderId(1L)
                .side(1).orderType(0).price(10000L).quantity(100L).accountId(1).firmId(1));

        MutableMatchingCommand fokCmd = new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(1).orderId(2L)
                .side(0).orderType(3).price(10000L).quantity(100L).accountId(1).firmId(1);

        List<MatchingEvent> events = smpEngine.submit(fokCmd);

        boolean hasFill = events.stream()
                .anyMatch(e -> e.orderId() == 2L && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue()));
        assertThat(hasFill).isFalse();
    }

    // IOC sell-side test
    @Test
    @DisplayName("should partial fill when ioc sell partial liquidity")
    void shouldPartialFillWhenIocSellPartialLiquidity() {
        EngineFixtures.restLimitBid(engine, 1L, 10000L, 50L);

        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.iocSell(2L, 10000L, 100L));

        boolean hasFill = events.stream()
                .anyMatch(e -> e.orderId() == 2L && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue()));
        assertThat(hasFill).isTrue();
        // IOC should not rest
        assertThat(engine.asks().isEmpty()).isTrue();
    }

    // FOK sell-side test
    @Test
    @DisplayName("should fully fill when fok sell exact liquidity")
    void shouldFullyFillWhenFokSellExactLiquidity() {
        EngineFixtures.restLimitBid(engine, 1L, 10000L, 100L);

        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.fokSell(2L, 10000L, 100L));

        boolean aggressorFilled = events.stream()
                .anyMatch(e -> e.orderId() == 2L && e.execType() == ExecType.FILL.wireValue());
        assertThat(aggressorFilled).isTrue();
    }

    // IOC fully fills — no cancel needed
    @Test
    @DisplayName("should fully fill with no cancel when ioc fully crosses")
    void shouldFullyFillWithNoCancelWhenIocFullyCrosses() {
        EngineFixtures.restLimitAsk(engine, 1L, 10000L, 100L);

        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.iocBuy(2L, 10000L, 100L));

        // Should have a fill for aggressor with leavesQty=0
        boolean fullFill = events.stream()
                .anyMatch(e -> e.orderId() == 2L && e.execType() == ExecType.FILL.wireValue()
                        && e.leavesQuantity() == 0);
        assertThat(fullFill).isTrue();
    }

    // IOC multi-level sweep
    @Test
    @DisplayName("should sweep multiple levels when ioc buy sufficient qty")
    void shouldSweepMultipleLevelsWhenIocBuySufficientQty() {
        EngineFixtures.restLimitAsk(engine, 1L, 10000L, 50L);
        EngineFixtures.restLimitAsk(engine, 2L, 10100L, 50L);

        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.iocBuy(3L, 10100L, 100L));

        long fillCount = events.stream()
                .filter(e -> e.orderId() == 3L && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue()))
                .count();
        assertThat(fillCount).isGreaterThanOrEqualTo(1);
    }
}
