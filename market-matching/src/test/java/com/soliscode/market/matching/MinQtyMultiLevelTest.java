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
    @DisplayName("should skip resting order when remaining less than min qty")
    void shouldSkipRestingOrderWhenRemainingLessThanMinQty() {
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
    @DisplayName("should continue sweep after skipping min qty order")
    void shouldContinueSweepAfterSkippingMinQtyOrder() {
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
    @DisplayName("should continue sweep across levels after skipping min qty order")
    void shouldContinueSweepAcrossLevelsAfterSkippingMinQtyOrder() {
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
    @DisplayName("should skip resting order when fill less than aggressive min qty")
    void shouldSkipRestingOrderWhenFillLessThanAggressiveMinQty() {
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
    @DisplayName("should fill when aggressive min qty is met")
    void shouldFillWhenAggressiveMinQtyIsMet() {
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
    @DisplayName("should continue to next resting when aggressive min qty not met on first")
    void shouldContinueToNextRestingWhenAggressiveMinQtyNotMetOnFirst() {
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
    @DisplayName("should apply both min qty checks")
    void shouldApplyBothMinQtyChecks() {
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
    @DisplayName("should fok dry run mirror min qty resting side skip")
    void shouldFokDryRunMirrorMinQtyRestingSideSkip() {
        // Resting ask: qty=100, minQty=80 at 10000
        MutableMatchingCommand askCmd = MatchingCommandFixtures.limitSell(1L, 10000L, 100L);
        askCmd.minQuantity(80L);
        engine.submit(askCmd);

        // FOK buy for 50 — computeFillableQty should return 0 (minQty not met)
        long fillable = engine.computeFillableQty(MatchingCommandFixtures.fokBuy(2L, 10000L, 50L));
        assertThat(fillable).isEqualTo(0L);
    }

    @Test
    @DisplayName("should fok dry run skip min qty and find next")
    void shouldFokDryRunSkipMinQtyAndFindNext() {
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
    @DisplayName("should skip resting min qty on market order sweep")
    void shouldSkipRestingMinQtyOnMarketOrderSweep() {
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
    @DisplayName("should fill when min qty is zero")
    void shouldFillWhenMinQtyIsZero() {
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
    @DisplayName("should skip resting bid when min qty not met sell sweep")
    void shouldSkipRestingBidWhenMinQtyNotMetSellSweep() {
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
    @DisplayName("should cross to next level when all orders at level have unsatisfied min qty")
    void shouldCrossToNextLevelWhenAllOrdersAtLevelHaveUnsatisfiedMinQty() {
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
    @DisplayName("should fill resting min qty order when remaining still above min qty")
    void shouldFillRestingMinQtyOrderWhenRemainingStillAboveMinQty() {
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
