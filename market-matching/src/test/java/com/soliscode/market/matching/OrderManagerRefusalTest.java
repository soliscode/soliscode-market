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

import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.RefusalReason;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0219 — a cancel or cancel/replace the order manager cannot apply is **refused**: one
/// `REJECTED` event carrying the refused request's type and the reason, with the order and the
/// book exactly as they were. Before, such a request was ignored (no event) or applied anyway.
@Tag("unit")
class OrderManagerRefusalTest {

    private static final int MAX_ORDERS = 64;
    /// The book can hold this many price levels across both sides.
    private static final int MAX_LEVELS = 3;

    private OrderManager orderManager;
    private ClobMatchingEngine engine;

    @BeforeEach
    void setUp() {
        OrderEntryPool entryPool = new OrderEntryPool(MAX_ORDERS);
        OrderStatePool statePool = new OrderStatePool(MAX_ORDERS);
        StopEntryPool stopEntryPool = new StopEntryPool(MAX_ORDERS);
        ArrayDequePool<StopEntry> stopDequePool = new ArrayDequePool<>(16, 8);
        StopList stopList = new StopList(64, MAX_ORDERS, stopEntryPool, stopDequePool, 8);
        orderManager = new OrderManager(MAX_ORDERS, statePool, stopList);
        ArrayDequePool<OrderEntry> dequePool = new ArrayDequePool<>(MAX_LEVELS, 8);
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

    // ---------------------------------------------------------------- order no longer open

    @Test
    @DisplayName("cancel of an order the engine does not hold is refused as not open")
    void cancelOfAnOrderTheEngineDoesNotHoldIsRefusedAsNotOpen() {
        List<MatchingEvent> events = orderManager.process(MatchingCommandFixtures.cancel(99L), engine);

        assertRefusal(events, 99L, CommandType.CANCEL, RefusalReason.ORDER_NOT_OPEN);
    }

    @Test
    @DisplayName("replace of an order the engine does not hold is refused as not open")
    void replaceOfAnOrderTheEngineDoesNotHoldIsRefusedAsNotOpen() {
        List<MatchingEvent> events = orderManager.process(replace(99L, 10_000L, 100L), engine);

        assertRefusal(events, 99L, CommandType.CANCEL_REPLACE, RefusalReason.ORDER_NOT_OPEN);
    }

    @Test
    @DisplayName("cancel and replace of a filled order are refused as not open")
    void cancelAndReplaceOfAFilledOrderAreRefusedAsNotOpen() {
        orderManager.process(MatchingCommandFixtures.limitSell(10L, 10_000L, 100L), engine);
        orderManager.process(MatchingCommandFixtures.limitBuy(20L, 10_000L, 100L), engine);
        assertThat(orderManager.getState(10L)).as("filled").isNull();

        assertRefusal(orderManager.process(MatchingCommandFixtures.cancel(10L), engine),
                10L, CommandType.CANCEL, RefusalReason.ORDER_NOT_OPEN);
        assertRefusal(orderManager.process(replace(20L, 10_100L, 100L), engine),
                20L, CommandType.CANCEL_REPLACE, RefusalReason.ORDER_NOT_OPEN);
    }

    @Test
    @DisplayName("second cancel of a cancelled order is refused as not open")
    void secondCancelOfACancelledOrderIsRefusedAsNotOpen() {
        orderManager.process(MatchingCommandFixtures.limitBuy(20L, 10_000L, 100L), engine);
        List<MatchingEvent> first = orderManager.process(MatchingCommandFixtures.cancel(20L), engine);
        assertThat(first).anyMatch(e -> e.execType() == ExecType.CANCELLED.wireValue());

        assertRefusal(orderManager.process(MatchingCommandFixtures.cancel(20L), engine),
                20L, CommandType.CANCEL, RefusalReason.ORDER_NOT_OPEN);
    }

    // ---------------------------------------------------------------- replace the order cannot take

    @Test
    @DisplayName("replace changing the order type class is refused and the order is unchanged")
    void replaceChangingTheOrderTypeClassIsRefusedAndTheOrderIsUnchanged() {
        orderManager.process(MatchingCommandFixtures.limitBuy(20L, 10_000L, 100L), engine);

        List<MatchingEvent> events = orderManager.process(
                replace(20L, 10_000L, 100L).orderType(OrderType.MARKET.wireValue()), engine);

        assertRefusal(events, 20L, CommandType.CANCEL_REPLACE, RefusalReason.ORDER_TYPE_CHANGE);
        assertUnchanged(20L, 10_000L, 100L, OrderType.LIMIT.wireValue());
    }

    @Test
    @DisplayName("replace within the same type class is applied")
    void replaceWithinTheSameTypeClassIsApplied() {
        orderManager.process(MatchingCommandFixtures.limitBuy(20L, 10_000L, 100L), engine);

        // IOC is in the limit class (it reports as a limit order).
        List<MatchingEvent> events = orderManager.process(replace(20L, 10_000L, 80L), engine);

        assertThat(events).anyMatch(e -> e.execType() == ExecType.REPLACE.wireValue());
        assertThat(events).noneMatch(MatchingEvent::isRequestRefusal);
    }

    @Test
    @DisplayName("replace with quantity at or below the filled quantity is refused and the remainder stays in the book")
    void replaceWithQuantityAtOrBelowTheFilledQuantityIsRefusedAndTheRemainderStaysInTheBook() {
        orderManager.process(MatchingCommandFixtures.limitBuy(20L, 10_000L, 100L), engine);
        orderManager.process(MatchingCommandFixtures.limitSell(10L, 10_000L, 40L), engine);
        assertThat(orderManager.getState(20L).cumQty()).isEqualTo(40L);

        for (final long qty : new long[] {0L, 39L, 40L}) {
            List<MatchingEvent> events = orderManager.process(replace(20L, 10_000L, qty), engine);

            assertRefusal(events, 20L, CommandType.CANCEL_REPLACE, RefusalReason.QUANTITY_NOT_ABOVE_FILLED);
            assertThat(orderManager.getState(20L).leavesQty()).as("qty %d", qty).isEqualTo(60L);
            assertThat(engine.bids().isEmpty()).as("remainder still resting").isFalse();
        }

        // One above the filled quantity is a valid reduction to a remainder of 1.
        List<MatchingEvent> events = orderManager.process(replace(20L, 10_000L, 41L), engine);
        assertThat(events).anyMatch(e -> e.execType() == ExecType.REPLACE.wireValue() && e.leavesQuantity() == 1L);
    }

    @Test
    @DisplayName("replace needing a level the book cannot create is refused and the order is not lost")
    void replaceNeedingALevelTheBookCannotCreateIsRefusedAndTheOrderIsNotLost() {
        // Three levels used: bids at 10,000 (two orders) and 9,900, an ask at 10,100.
        orderManager.process(MatchingCommandFixtures.limitBuy(20L, 10_000L, 100L), engine);
        orderManager.process(MatchingCommandFixtures.limitBuy(21L, 10_000L, 100L), engine);
        orderManager.process(MatchingCommandFixtures.limitBuy(22L, 9_900L, 100L), engine);
        orderManager.process(MatchingCommandFixtures.limitSell(10L, 10_100L, 100L), engine);

        // Order 20 shares its level, so moving it to 9,950 needs a fourth level.
        List<MatchingEvent> events = orderManager.process(replace(20L, 9_950L, 100L), engine);

        assertRefusal(events, 20L, CommandType.CANCEL_REPLACE, RefusalReason.PRICE_LEVEL_LIMIT);
        assertUnchanged(20L, 10_000L, 100L, OrderType.LIMIT.wireValue());
        assertThat(engine.bids().canMoveLevel(10_000L, 9_950L)).isFalse();
    }

    @Test
    @DisplayName("replace to an existing level or from a level the order has alone is applied at the level limit")
    void replaceToAnExistingLevelOrFromALevelTheOrderHasAloneIsAppliedAtTheLevelLimit() {
        orderManager.process(MatchingCommandFixtures.limitBuy(20L, 10_000L, 100L), engine);
        orderManager.process(MatchingCommandFixtures.limitBuy(21L, 10_000L, 100L), engine);
        orderManager.process(MatchingCommandFixtures.limitBuy(22L, 9_900L, 100L), engine);
        orderManager.process(MatchingCommandFixtures.limitSell(10L, 10_100L, 100L), engine);

        // To a level that already exists.
        assertThat(orderManager.process(replace(20L, 9_900L, 100L), engine))
                .anyMatch(e -> e.execType() == ExecType.REPLACE.wireValue());
        // Order 21 is now alone at 10,000: leaving it frees the level it then needs.
        assertThat(orderManager.process(replace(21L, 9_950L, 100L), engine))
                .anyMatch(e -> e.execType() == ExecType.REPLACE.wireValue());
        assertThat(orderManager.getState(21L).price()).isEqualTo(9_950L);
    }

    // ---------------------------------------------------------------- helpers

    private static MutableMatchingCommand replace(final long orderId, final long price, final long qty) {
        return MatchingCommandFixtures.cancelReplace(orderId, price, qty);
    }

    private static void assertRefusal(final List<MatchingEvent> events, final long orderId,
                                      final CommandType refused, final RefusalReason reason) {
        assertThat(events).singleElement().satisfies(e -> {
            assertThat(e.orderId()).isEqualTo(orderId);
            assertThat(e.execType()).isEqualTo(ExecType.REJECTED.wireValue());
            assertThat(e.isRequestRefusal()).isTrue();
            assertThat(e.refusedCommandType()).isEqualTo(refused.wireValue());
            assertThat(e.refusalReason()).isEqualTo(reason.wireValue());
            assertThat(e.fillQuantity()).isZero();
        });
    }

    private void assertUnchanged(final long orderId, final long price, final long leaves, final int orderType) {
        OrderState state = orderManager.getState(orderId);
        assertThat(state).as("order still open").isNotNull();
        assertThat(state.price()).isEqualTo(price);
        assertThat(state.leavesQty()).isEqualTo(leaves);
        assertThat(state.orderType()).isEqualTo(orderType);
        assertThat(engine.bids().isEmpty()).isFalse();
    }
}
