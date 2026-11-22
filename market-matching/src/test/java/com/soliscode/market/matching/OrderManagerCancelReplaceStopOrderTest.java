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

/// Verifies cancel of a stop order that is still resting on the `StopList`
/// (pre-trigger) emits an ExecType=Cancelled event and removes it from the
/// stop list.
///
/// Covers AC-OL-12 (cancel of stop order in stop list) and the
/// `stopList.remove()` branch in `OrderManager.cancelOrderFromBook`.
@Tag("unit")
class OrderManagerCancelReplaceStopOrderTest {

    private static final int MAX_ORDERS = 64;

    private OrderEntryPool entryPool;
    private OrderStatePool statePool;
    private StopList stopList;
    private OrderManager orderManager;
    private ClobMatchingEngine engine;

    @BeforeEach
    void setUp() {
        entryPool = new OrderEntryPool(MAX_ORDERS);
        statePool = new OrderStatePool(MAX_ORDERS);
        StopEntryPool stopEntryPool = new StopEntryPool(MAX_ORDERS);
        @SuppressWarnings("unchecked")
        ArrayDequePool<StopEntry> stopDequePool = new ArrayDequePool<>(16, 8);
        stopList = new StopList(64, MAX_ORDERS, stopEntryPool, stopDequePool, 8);
        orderManager = new OrderManager(MAX_ORDERS, statePool, stopList);

        @SuppressWarnings("unchecked")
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

    @Test
    @DisplayName("cancel of resting stop order emits cancelled and removes from stop list")
    void cancelOfRestingStopOrderEmitsCancelledAndRemovesFromStopList() {
        // Submit a buy stop @11000 — sits on the stop list, not on the order book
        var stopCmd = MatchingCommandFixtures.stopBuy(50L, 11000L, 100L);
        List<MatchingEvent> ackEvents = orderManager.process(stopCmd, engine);

        // Stop order should be acknowledged with NEW
        boolean newAck = ackEvents.stream().anyMatch(e ->
                e.orderId() == 50L && e.execType() == ExecType.NEW.wireValue());
        assertThat(newAck).isTrue();
        assertThat(orderManager.getState(50L)).isNotNull();
        assertThat(stopList.size()).isEqualTo(1);
        assertThat(engine.bids().isEmpty()).isTrue();

        // Cancel the stop order before any trigger
        var cancelCmd = new MutableMatchingCommand()
                .commandType(2)
                .sessionId(1)
                .instrumentId(1)
                .orderId(50L);
        List<MatchingEvent> cancelEvents = orderManager.process(cancelCmd, engine);

        boolean cancelled = cancelEvents.stream().anyMatch(e ->
                e.orderId() == 50L && e.execType() == ExecType.CANCELLED.wireValue());
        assertThat(cancelled).isTrue();
        assertThat(orderManager.getState(50L)).isNull();
        assertThat(stopList.size()).isEqualTo(0);
    }
}
