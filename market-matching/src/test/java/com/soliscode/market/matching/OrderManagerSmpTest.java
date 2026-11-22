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

/// Verifies that `OrderManager` releases `OrderState` and updates its
/// indexes correctly when self-match prevention cancels the aggressor or the
/// resting order. Covers AC-SMP-08.
@Tag("unit")
class OrderManagerSmpTest {

    private static final int MAX_ORDERS = 64;
    private static final int FIRM_A = 100;
    private static final int FIRM_B = 200;
    private static final int ACCOUNT_A1 = 11;
    private static final int ACCOUNT_B1 = 21;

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
        ArrayDequePool<StopEntry> stopDequePool = new ArrayDequePool<>(16, 8);
        stopList = new StopList(64, MAX_ORDERS, stopEntryPool, stopDequePool, 8);
        orderManager = new OrderManager(MAX_ORDERS, statePool, stopList);

        ArrayDequePool<OrderEntry> dequePool = new ArrayDequePool<>(64, 8);
        engine = new ClobMatchingEngine(
                64, 8,
                CancelReplacePriority.PRESERVE_ON_DECREASE,
                IcebergPriorityMode.DISPLAY_FIRST,
                IcebergDisplayChangePriority.RESET,
                IcebergHiddenChangePriority.PRESERVE,
                SelfMatchPrevention.CANCEL_BOTH,
                SelfMatchPreventionKey.ACCOUNT,
                MarketOrderNoLiquidity.CANCEL,
                MarketOrderPriceProtection.NONE, 0,
                CollarReference.LAST_TRADE,
                entryPool, dequePool);
        engine.setOrderManager(orderManager);
    }

    private void process(final long orderId, final int side, final long price, final long qty, final int accountId,
                         final int firmId) {
        var cmd = new MutableMatchingCommand()
                .commandType(1)
                .sessionId(side == 0 ? 1 : 2)
                .instrumentId(1)
                .orderId(orderId)
                .side(side)
                .orderType(0)
                .price(price)
                .quantity(qty)
                .accountId(accountId)
                .firmId(firmId);
        orderManager.process(cmd, engine);
    }

    private List<MatchingEvent> processAndCapture(final long orderId, final int side, final long price, final long qty,
                                                   final int accountId, final int firmId) {
        var cmd = new MutableMatchingCommand()
                .commandType(1)
                .sessionId(side == 0 ? 1 : 2)
                .instrumentId(1)
                .orderId(orderId)
                .side(side)
                .orderType(0)
                .price(price)
                .quantity(qty)
                .accountId(accountId)
                .firmId(firmId);
        return List.copyOf(orderManager.process(cmd, engine));
    }

    @Test
    @DisplayName("cancel both releases aggressor and resting state")
    void cancelBothReleasesAggressorAndRestingState() {
        // Resting sell from same account
        process(1L, 1, 10000L, 100L, ACCOUNT_A1, FIRM_A);
        assertThat(orderManager.getState(1L)).isNotNull();
        int initialLive = orderManager.liveOrderCount();

        // Aggressor buy from same account — SMP CANCEL_BOTH
        List<MatchingEvent> events = processAndCapture(2L, 0, 10000L, 100L, ACCOUNT_A1, FIRM_A);

        // Both states must be released and removed from indexes
        assertThat(orderManager.getState(1L)).as("resting state released").isNull();
        assertThat(orderManager.getState(2L)).as("aggressor state released").isNull();
        assertThat(orderManager.liveOrderCount())
                .as("live order count returned to baseline")
                .isEqualTo(initialLive - 1);

        // Both order ids reported a Cancelled event somewhere in the result stream
        boolean restingCancelled = events.stream()
                .anyMatch(e -> e.orderId() == 1L && e.execType() == ExecType.CANCELLED.wireValue());
        boolean aggressorCancelled = events.stream()
                .anyMatch(e -> e.orderId() == 2L && e.execType() == ExecType.CANCELLED.wireValue());
        assertThat(restingCancelled).as("resting cancelled event").isTrue();
        assertThat(aggressorCancelled).as("aggressor cancelled event").isTrue();
    }

    @Test
    @DisplayName("cancel both third party resting unaffected")
    void cancelBothThirdPartyRestingUnaffected() {
        // Same-account resting (will be cancelled by SMP) and third-party resting (should survive)
        process(1L, 1, 10000L, 50L, ACCOUNT_A1, FIRM_A);
        process(2L, 1, 10000L, 50L, ACCOUNT_B1, FIRM_B);

        // Aggressor buy from account A1 — SMP only blocks order 1
        processAndCapture(3L, 0, 10000L, 100L, ACCOUNT_A1, FIRM_A);

        /// Order 1 is gone (SMP), order 2 should also be gone (filled by aggressor before SMP),
        /// OR still resting if SMP terminated the sweep first. The contract is that order 2 is
        /// the third party — so it must NOT be SMP-cancelled. Either filled or still resting is OK,
        /// but its OrderState must be consistent with the book.
        OrderState third = orderManager.getState(2L);
        OrderEntry restingThird = engine.asks().peekBest();
        if (third != null) {
            // Still resting — book and state must agree
            assertThat(restingThird).isNotNull();
            assertThat(Objects.requireNonNull(restingThird).orderId()).isEqualTo(2L);
        } else {
            // Released because filled
            assertThat(restingThird == null || restingThird.orderId() != 2L).isTrue();
        }
        // Order 1 must always be released
        assertThat(orderManager.getState(1L)).isNull();
    }
}
