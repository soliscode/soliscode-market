/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.List;
import java.util.Objects;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;

/// Targeted unit tests for `IcebergPriorityMode.SAME_PRIORITY` — verifies
/// the iceberg refill is dispatched immediately at the tail of the price level
/// and that a single aggressor can sweep through multiple displayed clips
/// inside one matching submit (AC-ICE-04, AC-ICE-14).
@Tag("unit")
class IcebergPriorityModeSamePriorityTest {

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
        @SuppressWarnings("unchecked")
        ArrayDequePool<StopEntry> stopDequePool = new ArrayDequePool<>(16, 8);
        StopList stopList = new StopList(64, MAX_ORDERS, stopEntryPool, stopDequePool, 8);
        orderManager = new OrderManager(MAX_ORDERS, statePool, stopList);

        engine = EngineFixtures.engineWithIcebergMode(IcebergPriorityMode.SAME_PRIORITY);
        engine.setOrderManager(orderManager);
    }

    /// AC-ICE-04 / AC-ICE-14 — when an aggressor consumes the full resting
    /// iceberg entry, the engine refills a new clip from the hidden reserve at
    /// the tail of the price level (with a new timestamp) and the iceberg's
    /// `OrderState` is preserved by the OrderManager so the refilled
    /// clip remains tracked.
    @Test
    @DisplayName("iceberg entry fully consumed engine refills from hidden")
    void icebergEntryFullyConsumedEngineRefillsFromHidden() {
        // Iceberg sell: total=200, display=50 → hidden=150
        MutableMatchingCommand iceCmd = new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(1).orderId(1L)
                .side(1).orderType(0).price(10100L).quantity(200L)
                .displayQuantity(50L).accountId(2).firmId(1);
        orderManager.process(iceCmd, engine);

        OrderState ice = orderManager.getState(1L);
        assertThat(ice).isNotNull();
        assertThat(ice.isIceberg()).isTrue();
        assertThat(ice.hiddenQty()).isEqualTo(150L);

        /// Aggressive buy of 200 fully consumes the iceberg entry, triggering
        /// exactly one refill of min(displayQty=50, hiddenQty=150) = 50.
        List<MatchingEvent> events =
                engine.submit(MatchingCommandFixtures.limitBuy(2L, 10100L, 200L));

        boolean aggressorFilled = events.stream().anyMatch(e ->
                e.orderId() == 2L
                        && (e.execType() == ExecType.FILL.wireValue()
                            || e.execType() == ExecType.PARTIAL_FILL.wireValue())
                        && e.fillQuantity() == 200L);
        assertThat(aggressorFilled).isTrue();

        // After the refill, the engine state should expose a new ask at 10100
        // with a 50-quantity refilled clip and the iceberg's hidden reserve
        // decremented to 100.
        assertThat(ice.hiddenQty()).isEqualTo(100L);
        OrderEntry refilled = Objects.requireNonNull(engine.asks().peekBest());
        assertThat(refilled).isNotNull();
        assertThat(refilled.quantity()).isEqualTo(50L);
    }
}
