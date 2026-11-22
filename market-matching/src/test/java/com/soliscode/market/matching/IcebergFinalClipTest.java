/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.Objects;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;

/// Targeted unit tests for the iceberg "final clip" case (AC-ICE-05) — when the
/// remaining hidden reserve is smaller than the configured displayQty, the
/// refill emits a clip sized to the leftover hidden quantity instead of the
/// full displayQty. The `min(displayQty, hiddenQty)` branch in
/// `ClobMatchingEngine.sweepOppositeBook`.
@Tag("unit")
class IcebergFinalClipTest {

    private static final int MAX_ORDERS = 64;

    private OrderManager orderManager;
    private ClobMatchingEngine engine;

    @BeforeEach
    void setUp() {
        OrderStatePool statePool = new OrderStatePool(MAX_ORDERS);
        StopEntryPool stopEntryPool = new StopEntryPool(MAX_ORDERS);
        @SuppressWarnings("unchecked")
        ArrayDequePool<StopEntry> stopDequePool = new ArrayDequePool<>(16, 8);
        StopList stopList = new StopList(64, MAX_ORDERS, stopEntryPool, stopDequePool, 8);
        orderManager = new OrderManager(MAX_ORDERS, statePool, stopList);
        engine = EngineFixtures.engineWithIcebergMode(IcebergPriorityMode.SAME_PRIORITY);
        engine.setOrderManager(orderManager);
    }

    @Test
    @DisplayName("refill clip size is min of display and hidden when hidden less than display")
    void refillClipSizeIsMinOfDisplayAndHiddenWhenHiddenLessThanDisplay() {
        // Iceberg sell: total=130, display=100 → hidden=30 (less than displayQty)
        MutableMatchingCommand iceCmd = new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(1).orderId(1L)
                .side(1).orderType(0).price(10100L).quantity(130L)
                .displayQuantity(100L).accountId(2).firmId(1);
        orderManager.process(iceCmd, engine);

        OrderState ice = orderManager.getState(1L);
        assertThat(ice.hiddenQty()).isEqualTo(30L);

        // Aggressive buy of 130 fully consumes the resting iceberg entry,
        // triggering one refill. clipSize = min(displayQty=100, hiddenQty=30) = 30.
        engine.submit(MatchingCommandFixtures.limitBuy(2L, 10100L, 130L));

        assertThat(ice.hiddenQty()).isEqualTo(0L);
        OrderEntry refilled = Objects.requireNonNull(engine.asks().peekBest());
        assertThat(refilled).isNotNull();
        assertThat(refilled.quantity())
                .as("final stub clip is sized to remaining hidden, not displayQty")
                .isEqualTo(30L);
    }
}
