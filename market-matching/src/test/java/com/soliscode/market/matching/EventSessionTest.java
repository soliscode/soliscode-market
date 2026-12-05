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

import static org.assertj.core.api.Assertions.assertThat;

/// T-0522 (ADR 057, section 2): every event of an order carries the order's session, so that each
/// gateway keeps its own sessions' events: from the order's state or book entry, and from the command
/// for an event that a command makes with no order state left.
@Tag("unit")
class EventSessionTest {

    private static final int MAX_ORDERS = 64;
    private static final int BUYER = (1 << 16) | 5;
    private static final int SELLER = (2 << 16) | 9;

    private OrderManager orderManager;
    private ClobMatchingEngine engine;

    @BeforeEach
    void setUp() {
        OrderEntryPool entryPool = new OrderEntryPool(MAX_ORDERS);
        StopList stopList = new StopList(64, MAX_ORDERS, new StopEntryPool(MAX_ORDERS),
                new ArrayDequePool<>(16, 8), 8);
        orderManager = new OrderManager(MAX_ORDERS, new OrderStatePool(MAX_ORDERS), stopList);
        engine = new ClobMatchingEngine(64, 8, CancelReplacePriority.PRESERVE_ON_DECREASE,
                IcebergPriorityMode.SAME_PRIORITY, IcebergDisplayChangePriority.RESET,
                IcebergHiddenChangePriority.PRESERVE, SelfMatchPrevention.NONE, SelfMatchPreventionKey.ACCOUNT,
                MarketOrderNoLiquidity.CANCEL, MarketOrderPriceProtection.NONE, 0, CollarReference.LAST_TRADE,
                entryPool, new ArrayDequePool<>(8, 8));
        engine.setOrderManager(orderManager);
    }

    @Test
    @DisplayName("an ack, both sides of a fill, a replace and a cancel carry their orders' sessions")
    void eachOrderEventCarriesItsSession() {
        List<MatchingEvent> resting = orderManager.process(
                MatchingCommandFixtures.limitSell(10L, 10_000L, 100L).sessionId(SELLER), engine);
        assertThat(resting).extracting(MatchingEvent::sessionId).containsOnly(SELLER);

        List<MatchingEvent> trade = orderManager.process(
                MatchingCommandFixtures.limitBuy(20L, 10_000L, 40L).sessionId(BUYER), engine);
        assertThat(trade).filteredOn(e -> e.orderId() == 20L).extracting(MatchingEvent::sessionId)
                .containsOnly(BUYER);
        assertThat(trade).filteredOn(e -> e.orderId() == 10L).as("the resting side's fill, from its book entry")
                .extracting(MatchingEvent::sessionId).containsExactly(SELLER);

        List<MatchingEvent> replaced = orderManager.process(
                MatchingCommandFixtures.cancelReplace(10L, 10_100L, 80L).sessionId(SELLER), engine);
        assertThat(replaced).extracting(MatchingEvent::sessionId).containsOnly(SELLER);

        List<MatchingEvent> cancelled = orderManager.process(
                MatchingCommandFixtures.cancel(10L).sessionId(SELLER), engine);
        assertThat(cancelled).extracting(MatchingEvent::execType).contains(ExecType.CANCELLED.wireValue());
        assertThat(cancelled).extracting(MatchingEvent::sessionId).containsOnly(SELLER);
    }

    @Test
    @DisplayName("a refused cancel of an order no longer open takes its session from the command")
    void aRefusalTakesTheCommandsSession() {
        List<MatchingEvent> refused = orderManager.process(MatchingCommandFixtures.cancel(99L).sessionId(BUYER),
                engine);
        assertThat(refused).hasSize(1);
        assertThat(refused.get(0).sessionId()).isEqualTo(BUYER);
    }

    @Test
    @DisplayName("a cancel of all of a session reports each order with its session")
    void aCancelOfAllCarriesTheSessions() {
        orderManager.process(MatchingCommandFixtures.limitBuy(30L, 9_000L, 10L).sessionId(BUYER), engine);
        orderManager.process(MatchingCommandFixtures.limitBuy(31L, 9_100L, 10L).sessionId(BUYER), engine);
        orderManager.cancelOrder(30L, engine, event ->
                assertThat(event.sessionId()).as("a cancel the venue makes").isEqualTo(BUYER));
    }
}
