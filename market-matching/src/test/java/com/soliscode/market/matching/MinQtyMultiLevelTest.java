package com.soliscode.market.matching;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for MinQty multi-level skip behavior in `ClobMatchingEngine`.
/// Verifies that the sweep loop continues (not breaks) past resting orders whose
/// minQty is not met, and that aggressive minQty is also checked correctly.
///
/// Covers AC-MQ-01 through AC-MQ-24.
@Tag("unit")
class MinQtyMultiLevelTest {

    private ClobMatchingEngine engine;

    @BeforeEach
    void setUp() {
        engine = EngineFixtures.defaultEngine();
    }

    // ---- AC-MQ-01: resting order with minQty skipped when remaining < minQty ----

    @Test
    void should_skipRestingOrder_when_remainingLessThanMinQty() {
        // Resting ask: qty=100, minQty=80
        MutableMatchingCommand askCmd = MatchingCommandFixtures.limitSell(1L, 10000L, 100L);
        askCmd.minQuantity(80L);
        engine.submit(askCmd);

        // Aggressive buy for 50 — cannot meet minQty=80, should skip
        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.iocBuy(2L, 10000L, 50L));

        boolean hasFill = events.stream()
                .anyMatch(e -> e.orderId() == 1L && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue()));
        assertThat(hasFill).isFalse();

        // Resting order should still be in the book
        assertThat(engine.asks().isEmpty()).isFalse();
    }

    // ---- AC-MQ-02: sweep continues to next resting order after skip ----

    @Test
    void should_continueSweep_afterSkippingMinQtyOrder() {
        // Resting ask 1: qty=100, minQty=80 at 10000
        MutableMatchingCommand ask1 = MatchingCommandFixtures.limitSell(1L, 10000L, 100L);
        ask1.minQuantity(80L);
        engine.submit(ask1);

        // Resting ask 2: qty=50, minQty=0 at 10000 (same price level)
        MutableMatchingCommand ask2 = MatchingCommandFixtures.limitSell(3L, 10000L, 50L);
        engine.submit(ask2);

        // Aggressive buy for 50 — skips orderId=1 (minQty=80), fills from orderId=3
        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.iocBuy(2L, 10000L, 50L));

        // orderId=1 should NOT be filled
        boolean fill1 = events.stream()
                .anyMatch(e -> e.orderId() == 1L && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue()));
        assertThat(fill1).isFalse();

        // orderId=3 SHOULD be filled
        boolean fill3 = events.stream()
                .anyMatch(e -> e.orderId() == 3L && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue()));
        assertThat(fill3).isTrue();
    }

    // ---- AC-MQ-03: sweep continues across price levels after skip ----

    @Test
    void should_continueSweepAcrossLevels_afterSkippingMinQtyOrder() {
        // Resting ask 1: qty=100, minQty=80 at 10000
        MutableMatchingCommand ask1 = MatchingCommandFixtures.limitSell(1L, 10000L, 100L);
        ask1.minQuantity(80L);
        engine.submit(ask1);

        // Resting ask 2: qty=50, minQty=0 at 10100 (different price level)
        MutableMatchingCommand ask2 = MatchingCommandFixtures.limitSell(3L, 10100L, 50L);
        engine.submit(ask2);

        // Aggressive buy for 50 at 10100 — skips orderId=1 (minQty=80), fills from orderId=3
        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.iocBuy(2L, 10100L, 50L));

        boolean fill1 = events.stream()
                .anyMatch(e -> e.orderId() == 1L && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue()));
        assertThat(fill1).isFalse();

        boolean fill3 = events.stream()
                .anyMatch(e -> e.orderId() == 3L && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue()));
        assertThat(fill3).isTrue();
    }

    // ---- AC-MQ-04: aggressive minQty check — skip when fill < aggressive minQty ----

    @Test
    void should_skipRestingOrder_when_fillLessThanAggressiveMinQty() {
        // Resting ask: qty=30, no minQty at 10000
        engine.submit(MatchingCommandFixtures.limitSell(1L, 10000L, 30L));

        /// Aggressive IOC buy: qty=100, minQty=50 at 10000
        /// fillQty = min(100, 30) = 30 < 50 (aggressive minQty) — skip
        /// Use IOC to prevent resting (which would cross the book)
        MutableMatchingCommand buyCmd = MatchingCommandFixtures.iocBuy(2L, 10000L, 100L);
        buyCmd.minQuantity(50L);
        List<MatchingEvent> events = engine.submit(buyCmd);

        boolean fill1 = events.stream()
                .anyMatch(e -> e.orderId() == 1L && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue()));
        assertThat(fill1).isFalse();
    }

    // ---- AC-MQ-05: aggressive minQty satisfied — fill proceeds ----

    @Test
    void should_fill_when_aggressiveMinQtyIsMet() {
        // Resting ask: qty=100, no minQty at 10000
        engine.submit(MatchingCommandFixtures.limitSell(1L, 10000L, 100L));

        // Aggressive buy: qty=100, minQty=50 — fillQty = min(100,100) = 100 >= 50
        MutableMatchingCommand buyCmd = MatchingCommandFixtures.limitBuy(2L, 10000L, 100L);
        buyCmd.minQuantity(50L);
        List<MatchingEvent> events = engine.submit(buyCmd);

        boolean fill = events.stream()
                .anyMatch(e -> e.orderId() == 1L && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue()));
        assertThat(fill).isTrue();
    }

    // ---- AC-MQ-06: aggressive minQty continues to next resting ----

    @Test
    void should_continueToNextResting_when_aggressiveMinQtyNotMetOnFirst() {
        // Resting ask 1: qty=30 at 10000
        engine.submit(MatchingCommandFixtures.limitSell(1L, 10000L, 30L));

        // Resting ask 2: qty=80 at 10000 (same level)
        engine.submit(MatchingCommandFixtures.limitSell(3L, 10000L, 80L));

        /// Aggressive IOC buy: qty=100, minQty=50
        /// fillQty vs orderId=1: min(100,30)=30 < 50 (skip)
        /// fillQty vs orderId=3: min(100,80)=80 >= 50 (fill)
        /// Use IOC to prevent residual from resting and crossing the book
        MutableMatchingCommand buyCmd = MatchingCommandFixtures.iocBuy(2L, 10000L, 100L);
        buyCmd.minQuantity(50L);
        List<MatchingEvent> events = engine.submit(buyCmd);

        boolean fill1 = events.stream()
                .anyMatch(e -> e.orderId() == 1L && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue()));
        assertThat(fill1).isFalse();

        boolean fill3 = events.stream()
                .anyMatch(e -> e.orderId() == 3L && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue()));
        assertThat(fill3).isTrue();
    }

    // ---- AC-MQ-07: both resting and aggressive minQty ----

    @Test
    void should_applyBothMinQtyChecks() {
        // Resting ask: qty=100, minQty=60 at 10000
        MutableMatchingCommand askCmd = MatchingCommandFixtures.limitSell(1L, 10000L, 100L);
        askCmd.minQuantity(60L);
        engine.submit(askCmd);

        /// Aggressive buy: qty=100, minQty=50
        /// fillQty = min(100, 100) = 100 >= 50 (aggressive OK) and 100 >= 60 (resting OK)
        MutableMatchingCommand buyCmd = MatchingCommandFixtures.limitBuy(2L, 10000L, 100L);
        buyCmd.minQuantity(50L);
        List<MatchingEvent> events = engine.submit(buyCmd);

        boolean fill = events.stream()
                .anyMatch(e -> e.orderId() == 1L && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue()));
        assertThat(fill).isTrue();
    }

    // ---- AC-MQ-08: FOK dry-run mirrors live sweep with minQty ----

    @Test
    void should_fokDryRunMirrorMinQty_restingSideSkip() {
        // Resting ask: qty=100, minQty=80 at 10000
        MutableMatchingCommand askCmd = MatchingCommandFixtures.limitSell(1L, 10000L, 100L);
        askCmd.minQuantity(80L);
        engine.submit(askCmd);

        // FOK buy for 50 — computeFillableQty should return 0 (minQty not met)
        long fillable = engine.computeFillableQty(MatchingCommandFixtures.fokBuy(2L, 10000L, 50L));
        assertThat(fillable).isEqualTo(0L);
    }

    @Test
    void should_fokDryRunSkipMinQtyAndFindNext() {
        // Resting ask 1: qty=100, minQty=80 at 10000
        MutableMatchingCommand ask1 = MatchingCommandFixtures.limitSell(1L, 10000L, 100L);
        ask1.minQuantity(80L);
        engine.submit(ask1);

        // Resting ask 2: qty=50, no minQty at 10000
        engine.submit(MatchingCommandFixtures.limitSell(3L, 10000L, 50L));

        // FOK buy for 50 — should skip orderId=1 (minQty=80) and find orderId=3
        long fillable = engine.computeFillableQty(MatchingCommandFixtures.fokBuy(2L, 10000L, 50L));
        assertThat(fillable).isEqualTo(50L);
    }

    // ---- AC-MQ-10: resting minQty on market order sweep ----

    @Test
    void should_skipRestingMinQty_onMarketOrderSweep() {
        // Resting ask: qty=100, minQty=80 at 10000
        MutableMatchingCommand askCmd = MatchingCommandFixtures.limitSell(1L, 10000L, 100L);
        askCmd.minQuantity(80L);
        engine.submit(askCmd);

        // Resting ask 2: qty=50, no minQty at 10100
        engine.submit(MatchingCommandFixtures.limitSell(3L, 10100L, 50L));

        // Market buy for 50 — skips orderId=1 (minQty=80), fills from orderId=3
        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.marketBuy(2L, 50L));

        boolean fill1 = events.stream()
                .anyMatch(e -> e.orderId() == 1L && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue()));
        assertThat(fill1).isFalse();

        boolean fill3 = events.stream()
                .anyMatch(e -> e.orderId() == 3L && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue()));
        assertThat(fill3).isTrue();
    }

    // ---- AC-MQ-11: zero minQty treated as no constraint ----

    @Test
    void should_fill_when_minQtyIsZero() {
        MutableMatchingCommand askCmd = MatchingCommandFixtures.limitSell(1L, 10000L, 100L);
        askCmd.minQuantity(0L);
        engine.submit(askCmd);

        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.limitBuy(2L, 10000L, 10L));

        boolean fill = events.stream()
                .anyMatch(e -> e.orderId() == 1L && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue()));
        assertThat(fill).isTrue();
    }

    // ---- AC-MQ-12: resting minQty skip on sell side ----

    @Test
    void should_skipRestingBid_when_minQtyNotMet_sellSweep() {
        // Resting bid: qty=100, minQty=80 at 10000
        MutableMatchingCommand bidCmd = MatchingCommandFixtures.limitBuy(1L, 10000L, 100L);
        bidCmd.minQuantity(80L);
        engine.submit(bidCmd);

        // Resting bid 2: qty=50, no minQty at 10000
        engine.submit(MatchingCommandFixtures.limitBuy(3L, 10000L, 50L));

        // IOC sell for 50 — skips orderId=1 (minQty=80), fills from orderId=3
        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.iocSell(2L, 10000L, 50L));

        boolean fill1 = events.stream()
                .anyMatch(e -> e.orderId() == 1L && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue()));
        assertThat(fill1).isFalse();

        boolean fill3 = events.stream()
                .anyMatch(e -> e.orderId() == 3L && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue()));
        assertThat(fill3).isTrue();
    }

    // ---- AC-MQ-15: all orders at a level have unsatisfied minQty — sweep crosses to next level ----

    @Test
    void should_crossToNextLevel_when_allOrdersAtLevelHaveUnsatisfiedMinQty() {
        // Level 10000: two orders both with minQty=80
        MutableMatchingCommand ask1 = MatchingCommandFixtures.limitSell(1L, 10000L, 100L);
        ask1.minQuantity(80L);
        engine.submit(ask1);

        MutableMatchingCommand ask2 = MatchingCommandFixtures.limitSell(3L, 10000L, 100L);
        ask2.minQuantity(80L);
        engine.submit(ask2);

        // Level 10100: one order with no minQty
        engine.submit(MatchingCommandFixtures.limitSell(4L, 10100L, 50L));

        // Buy 50 at 10100 — cannot fill either at 10000, should fill at 10100
        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.iocBuy(5L, 10100L, 50L));

        boolean fill4 = events.stream()
                .anyMatch(e -> e.orderId() == 4L && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue()));
        assertThat(fill4).isTrue();
    }

    // ---- AC-MQ-20: resting minQty satisfied after partial fill reduces remaining ----

    @Test
    void should_fillRestingMinQtyOrder_when_remainingStillAboveMinQty() {
        // Resting ask 1: qty=50, no minQty
        engine.submit(MatchingCommandFixtures.limitSell(1L, 10000L, 50L));

        // Resting ask 2: qty=100, minQty=30
        MutableMatchingCommand ask2 = MatchingCommandFixtures.limitSell(3L, 10000L, 100L);
        ask2.minQuantity(30L);
        engine.submit(ask2);

        /// Buy 100 at 10000 — fills 50 from orderId=1, remaining=50
        /// fillQty vs orderId=3: min(50, 100) = 50 >= 30 (minQty met), fill proceeds
        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.limitBuy(2L, 10000L, 100L));

        boolean fill1 = events.stream()
                .anyMatch(e -> e.orderId() == 1L && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue()));
        assertThat(fill1).isTrue();

        boolean fill3 = events.stream()
                .anyMatch(e -> e.orderId() == 3L && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue()));
        assertThat(fill3).isTrue();
    }
}
