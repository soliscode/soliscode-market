/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.List;
import java.util.Objects;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for iceberg order refill behavior in `ClobMatchingEngine`.
/// Covers AC-ICE-01 through AC-ICE-27 (testable subset).
///
/// Iceberg refill requires an `OrderManager` to be set on the engine
/// so that `OrderState` can be looked up during the sweep.
@Tag("unit")
class IcebergRefillTest {

    private record EngineWithManager(ClobMatchingEngine engine, OrderManager manager) {}

    private static EngineWithManager buildIcebergEngine(final IcebergPriorityMode mode) {
        ClobMatchingEngine engine = EngineFixtures.engineWithIcebergMode(mode);
        OrderStatePool statePool = new OrderStatePool(256);
        StopEntryPool stopEntryPool = new StopEntryPool(64);
        ArrayDequePool<StopEntry> stopDequePool = new ArrayDequePool<>(64, 8);
        StopList stopList = new StopList(64, 256, stopEntryPool, stopDequePool, 10);
        OrderManager mgr = new OrderManager(256, statePool, stopList);
        engine.setOrderManager(mgr);
        return new EngineWithManager(engine, mgr);
    }

    // ---- AC-ICE-01: resting iceberg refills after full qty consumed (SAME_PRIORITY) ----

    @Test
    @DisplayName("should refill iceberg when full qty consumed same priority")
    void shouldRefillIcebergWhenFullQtyConsumedSamePriority() {
        var env = buildIcebergEngine(IcebergPriorityMode.SAME_PRIORITY);
        ClobMatchingEngine engine = env.engine();
        OrderManager mgr = env.manager();

        /// Submit iceberg ask: totalQty=200, displayQty=50
        /// With empty bid book, it will rest with qty=200
        MutableMatchingCommand iceCmd = new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(1).orderId(1L)
                .side(1).orderType(0).price(10000L).quantity(200L)
                .displayQuantity(50L).accountId(2).firmId(1);
        mgr.process(iceCmd, engine);

        // Verify state was created with iceberg fields
        OrderState state = mgr.getState(1L);
        assertThat(state).isNotNull();
        assertThat(state.isIceberg()).isTrue();
        assertThat(state.displayQty()).isEqualTo(50L);
        assertThat(state.hiddenQty()).isEqualTo(150L);

        // Aggressive buy consumes the full 200
        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.limitBuy(2L, 10000L, 200L));

        // Should get fills
        boolean fill = events.stream()
                .anyMatch(e -> e.orderId() == 2L && e.execType() == ExecType.FILL.wireValue());
        assertThat(fill).isTrue();

        // After consuming the full qty (200), the entry goes to zero.
        // Refill fires: clipSize = min(displayQty=50, hiddenQty=150) = 50
        // hiddenQty becomes 150 - 50 = 100
        assertThat(state.hiddenQty()).isEqualTo(100L);

        // Iceberg should have refilled in the book
        assertThat(engine.asks().isEmpty()).isFalse();
        OrderEntry refilled = Objects.requireNonNull(engine.asks().peekBest());
        assertThat(refilled).isNotNull();
        assertThat(refilled.quantity()).isEqualTo(50L);
    }

    // ---- AC-ICE-02: refill quantity = min(displayQty, hiddenQty) when hidden < display ----

    @Test
    @DisplayName("should refill min of display and hidden when hidden less than display")
    void shouldRefillMinOfDisplayAndHiddenWhenHiddenLessThanDisplay() {
        var env = buildIcebergEngine(IcebergPriorityMode.SAME_PRIORITY);
        ClobMatchingEngine engine = env.engine();
        OrderManager mgr = env.manager();

        // Iceberg ask: totalQty=130, displayQty=100 => hiddenQty=30
        MutableMatchingCommand iceCmd = new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(1).orderId(1L)
                .side(1).orderType(0).price(10000L).quantity(130L)
                .displayQuantity(100L).accountId(2).firmId(1);
        mgr.process(iceCmd, engine);

        OrderState state = mgr.getState(1L);
        assertThat(state.hiddenQty()).isEqualTo(30L);

        // Consume all 130
        engine.submit(MatchingCommandFixtures.limitBuy(2L, 10000L, 130L));

        // Refill should be min(100, 30) = 30
        assertThat(state.hiddenQty()).isEqualTo(0L);
        OrderEntry refilled = Objects.requireNonNull(engine.asks().peekBest());
        assertThat(refilled).isNotNull();
        assertThat(refilled.quantity()).isEqualTo(30L);
    }

    // ---- AC-ICE-03: hidden quantity decremented correctly across multiple sweeps ----

    @Test
    @DisplayName("should decrement hidden qty across multiple refills")
    void shouldDecrementHiddenQtyAcrossMultipleRefills() {
        var env = buildIcebergEngine(IcebergPriorityMode.SAME_PRIORITY);
        ClobMatchingEngine engine = env.engine();
        OrderManager mgr = env.manager();

        // Iceberg ask: totalQty=80, displayQty=20 => hiddenQty=60
        MutableMatchingCommand iceCmd = new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(1).orderId(1L)
                .side(1).orderType(0).price(10000L).quantity(80L)
                .displayQuantity(20L).accountId(2).firmId(1);
        mgr.process(iceCmd, engine);

        OrderState state = mgr.getState(1L);
        assertThat(state.hiddenQty()).isEqualTo(60L);

        // First sweep: consume all 80, refill with min(20, 60)=20, hidden=40
        engine.submit(MatchingCommandFixtures.limitBuy(2L, 10000L, 80L));
        assertThat(state.hiddenQty()).isEqualTo(40L);

        // Second sweep: consume refilled 20, refill with min(20, 40)=20, hidden=20
        engine.submit(MatchingCommandFixtures.limitBuy(3L, 10000L, 20L));
        assertThat(state.hiddenQty()).isEqualTo(20L);

        // Third sweep: consume refilled 20, refill with min(20, 20)=20, hidden=0
        engine.submit(MatchingCommandFixtures.limitBuy(4L, 10000L, 20L));
        assertThat(state.hiddenQty()).isEqualTo(0L);

        // Fourth sweep: consume last 20 -- no more hidden, book should be empty
        engine.submit(MatchingCommandFixtures.limitBuy(5L, 10000L, 20L));
        assertThat(engine.asks().isEmpty()).isTrue();
    }

    // ---- AC-ICE-05: no refill when hidden qty is 0 ----

    @Test
    @DisplayName("should not refill when hidden qty is zero")
    void shouldNotRefillWhenHiddenQtyIsZero() {
        var env = buildIcebergEngine(IcebergPriorityMode.SAME_PRIORITY);
        ClobMatchingEngine engine = env.engine();
        OrderManager mgr = env.manager();

        // Iceberg ask: totalQty=50, displayQty=50 => hiddenQty=0
        MutableMatchingCommand iceCmd = new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(1).orderId(1L)
                .side(1).orderType(0).price(10000L).quantity(50L)
                .displayQuantity(50L).accountId(2).firmId(1);
        mgr.process(iceCmd, engine);

        engine.submit(MatchingCommandFixtures.limitBuy(2L, 10000L, 50L));

        // Book should be empty (no refill since hidden=0)
        assertThat(engine.asks().isEmpty()).isTrue();
    }

    // ---- AC-ICE-06: non-iceberg order is released back to pool ----

    @Test
    @DisplayName("should release to pool when non iceberg fully filled")
    void shouldReleaseToPoolWhenNonIcebergFullyFilled() {
        var env = buildIcebergEngine(IcebergPriorityMode.SAME_PRIORITY);
        ClobMatchingEngine engine = env.engine();
        OrderManager mgr = env.manager();

        // Non-iceberg (displayQty=0)
        mgr.process(MatchingCommandFixtures.limitSell(1L, 10000L, 100L), engine);

        int availableBefore = engine.orderEntryPool().available();
        engine.submit(MatchingCommandFixtures.limitBuy(2L, 10000L, 100L));

        assertThat(engine.orderEntryPool().available()).isEqualTo(availableBefore + 1);
        assertThat(engine.asks().isEmpty()).isTrue();
    }

    // ---- AC-ICE-10: refilled order goes to tail of price level with new timestamp ----

    @Test
    @DisplayName("should refill at tail of price level with new timestamp")
    void shouldRefillAtTailOfPriceLevelWithNewTimestamp() {
        var env = buildIcebergEngine(IcebergPriorityMode.SAME_PRIORITY);
        ClobMatchingEngine engine = env.engine();
        OrderManager mgr = env.manager();

        // Iceberg ask at 10000: totalQty=150, displayQty=50 => hiddenQty=100
        MutableMatchingCommand iceCmd = new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(1).orderId(1L)
                .side(1).orderType(0).price(10000L).quantity(150L)
                .displayQuantity(50L).accountId(2).firmId(1);
        mgr.process(iceCmd, engine);

        // Another ask at same price submitted AFTER iceberg
        mgr.process(MatchingCommandFixtures.limitSell(3L, 10000L, 50L), engine);

        // Buy 150 -- should consume iceberg's full 150 first (time priority),
        // then orderId=3 remains. Refill fires: 50 clip at tail.
        engine.submit(MatchingCommandFixtures.limitBuy(2L, 10000L, 150L));

        // orderId=3 should now be first in the book (refilled iceberg at tail)
        OrderEntry best = Objects.requireNonNull(engine.asks().peekBest());
        assertThat(best).isNotNull();
        assertThat(best.orderId()).isEqualTo(3L);
    }

    // ---- AC-ICE-12: iceberg on bid side works similarly ----

    @Test
    @DisplayName("should refill iceberg bid when full qty consumed")
    void shouldRefillIcebergBidWhenFullQtyConsumed() {
        var env = buildIcebergEngine(IcebergPriorityMode.SAME_PRIORITY);
        ClobMatchingEngine engine = env.engine();
        OrderManager mgr = env.manager();

        // Iceberg bid: totalQty=150, displayQty=50 => hiddenQty=100
        MutableMatchingCommand iceCmd = MatchingCommandFixtures.icebergLimitBuy(1L, 10000L, 150L, 50L);
        mgr.process(iceCmd, engine);

        OrderState state = mgr.getState(1L);
        assertThat(state.isIceberg()).isTrue();
        assertThat(state.hiddenQty()).isEqualTo(100L);

        // Aggressive sell consumes all 150
        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.limitSell(2L, 10000L, 150L));

        boolean fill = events.stream()
                .anyMatch(e -> e.orderId() == 2L && e.execType() == ExecType.FILL.wireValue());
        assertThat(fill).isTrue();

        // Refill should have occurred
        assertThat(engine.bids().isEmpty()).isFalse();
        assertThat(state.hiddenQty()).isEqualTo(50L); // 100 - 50 = 50
    }
}
