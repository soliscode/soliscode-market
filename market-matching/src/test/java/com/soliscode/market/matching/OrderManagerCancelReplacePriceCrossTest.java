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

/// Verifies that `OrderManager.processCancelReplace` correctly handles a
/// cancel/replace whose new price crosses the opposite book: the existing
/// resting order is removed, and the replacement re-enters the engine and
/// sweeps fills before resting (or fully filling).
///
/// Covers AC-OL-28 (cancel/replace upward through the spread).
@Tag("unit")
class OrderManagerCancelReplacePriceCrossTest {

    private static final int MAX_ORDERS = 64;

    private OrderEntryPool entryPool;
    private OrderStatePool statePool;
    private OrderManager orderManager;
    private ClobMatchingEngine engine;

    @BeforeEach
    void setUp() {
        entryPool = new OrderEntryPool(MAX_ORDERS);
        statePool = new OrderStatePool(MAX_ORDERS);
        StopEntryPool stopEntryPool = new StopEntryPool(MAX_ORDERS);
        ArrayDequePool<StopEntry> stopDequePool = new ArrayDequePool<>(16, 8);
        StopList stopList = new StopList(64, MAX_ORDERS, stopEntryPool, stopDequePool, 8);
        orderManager = new OrderManager(MAX_ORDERS, statePool, stopList);

        ArrayDequePool<OrderEntry> dequePool = new ArrayDequePool<>(64, 8);
        engine = new ClobMatchingEngine(
                64, 8,
                CancelReplacePriority.PRESERVE_ON_DECREASE,
                IcebergPriorityMode.SAME_PRIORITY,
                IcebergDisplayChangePriority.RESET,
                IcebergHiddenChangePriority.PRESERVE,
                SelfMatchPrevention.NONE,
                SelfMatchPreventionKey.ACCOUNT,
                MarketOrderNoLiquidity.CANCEL,
                MarketOrderPriceProtection.NONE, 0,
                CollarReference.LAST_TRADE,
                entryPool, dequePool);
        engine.setOrderManager(orderManager);
    }

    private MutableMatchingCommand cancelReplace(final long orderId, final int side, final long newPrice,
                                                 final long newQty) {
        return new MutableMatchingCommand()
                .commandType(3)        // CANCEL_REPLACE
                .sessionId(1)
                .instrumentId(1)
                .orderId(orderId)
                .side(side)
                .orderType(0)          // LIMIT
                .price(newPrice)
                .quantity(newQty)
                .accountId(1)
                .firmId(1);
    }

    @Test
    @DisplayName("price up replacement crosses book and fills")
    void priceUpReplacementCrossesBookAndFills() {
        // CLIENT2-style sell rests at 10100 quantity 100 (different account)
        var sell = MatchingCommandFixtures.limitSell(10L, 10100L, 100L);
        orderManager.process(sell, engine);
        assertThat(orderManager.getState(10L)).isNotNull();

        // CLIENT1 buy rests at 10000 quantity 100
        var buy = MatchingCommandFixtures.limitBuy(20L, 10000L, 100L);
        orderManager.process(buy, engine);
        assertThat(orderManager.getState(20L)).isNotNull();

        // Cancel/replace the buy upward to 10100 (crosses the resting sell @10100)
        List<MatchingEvent> events = orderManager.process(
                cancelReplace(20L, 0, 10100L, 100L), engine);

        // Aggressor (orderId=20) should now be filled and removed from state
        boolean aggressorFill = events.stream().anyMatch(e ->
                e.orderId() == 20L
                        && (e.execType() == ExecType.FILL.wireValue()
                            || e.execType() == ExecType.PARTIAL_FILL.wireValue())
                        && e.fillQuantity() == 100L);
        assertThat(aggressorFill).isTrue();
        // Resting sell fully consumed
        assertThat(orderManager.getState(10L)).isNull();
        // Replacement is now fully filled
        assertThat(orderManager.getState(20L)).isNull();
        assertThat(engine.bids().isEmpty()).isTrue();
        assertThat(engine.asks().isEmpty()).isTrue();
    }

    @Test
    @DisplayName("a replacement's own fills are marked as the replace's, the resting order's not (T-0387)")
    void replacementsOwnFillsAreMarkedAsTheReplaces() {
        orderManager.process(MatchingCommandFixtures.limitSell(10L, 10100L, 40L), engine);
        orderManager.process(MatchingCommandFixtures.limitSell(11L, 10200L, 40L), engine);
        List<MatchingEvent> entry = orderManager.process(MatchingCommandFixtures.limitBuy(20L, 10100L, 100L), engine);
        assertThat(entry).as("a new order's fills").noneMatch(MatchingEvent::isReplaceFill);

        List<MatchingEvent> events = orderManager.process(
                cancelReplace(20L, 0, 10200L, 100L).clOrdId("RPL-1"), engine);

        MatchingEvent aggressorFill = events.stream()
                .filter(e -> e.orderId() == 20L && e.fillQuantity() > 0)
                .findFirst().orElseThrow();
        assertThat(aggressorFill.isReplaceFill()).isTrue();
        // T-0606 (ADR 064): a fill carries its order's ClOrdID, which is the replace's from the replace on.
        assertThat(aggressorFill.clOrdId()).isEqualTo("RPL-1");
        MatchingEvent restingFill = events.stream()
                .filter(e -> e.orderId() == 11L && e.fillQuantity() > 0)
                .findFirst().orElseThrow();
        assertThat(restingFill.isReplaceFill()).isFalse();
        assertThat(events).filteredOn(e -> e.execType() == ExecType.REPLACE.wireValue())
                .noneMatch(MatchingEvent::isReplaceFill);
        assertThat(events.indexOf(aggressorFill))
                .as("the fill comes before the replace's confirmation")
                .isLessThan(events.stream().filter(e -> e.execType() == ExecType.REPLACE.wireValue())
                        .findFirst().map(events::indexOf).orElseThrow());
    }

    @Test
    @DisplayName("price up replacement crosses book partial fill residual rests")
    void priceUpReplacementCrossesBookPartialFillResidualRests() {
        // Resting sell qty=40 @10100
        orderManager.process(MatchingCommandFixtures.limitSell(10L, 10100L, 40L), engine);

        // Resting buy qty=100 @10000
        orderManager.process(MatchingCommandFixtures.limitBuy(20L, 10000L, 100L), engine);

        // Replace buy upward to 10100 — crosses, fills 40, residual 60 rests at 10100
        List<MatchingEvent> events = orderManager.process(
                cancelReplace(20L, 0, 10100L, 100L), engine);

        boolean partial = events.stream().anyMatch(e ->
                e.orderId() == 20L
                        && (e.execType() == ExecType.FILL.wireValue()
                            || e.execType() == ExecType.PARTIAL_FILL.wireValue())
                        && e.fillQuantity() == 40L);
        assertThat(partial).isTrue();

        // Replacement still alive with leavesQty=60
        OrderState state = orderManager.getState(20L);
        assertThat(state).isNotNull();
        assertThat(state.cumQty()).isEqualTo(40L);
        assertThat(state.leavesQty()).isEqualTo(60L);
        // Residual rests on the bids at 10100
        assertThat(engine.bids().bestPrice()).isEqualTo(10100L);
        // No asks remain
        assertThat(engine.asks().isEmpty()).isTrue();
    }
}
