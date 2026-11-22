/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.RefusalReason;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/// T-0222 — an order the book has no room for is turned away, not thrown on.
///
/// The book here holds three price levels across both sides. With all three in use, a new
/// order at a fourth price used to throw `PoolExhaustedException` on the matching thread after
/// its state had been created: no reply to the participant, state left for an order that was
/// not in the book, and a command in the log that threw again on replay.
@Tag("unit")
class OrderManagerBookCapacityTest {

    private static final int MAX_LEVELS = 3;

    private OrderManager orderManager;
    private ClobMatchingEngine engine;
    private OrderEntryPool entryPool;
    private OrderStatePool statePool;

    @BeforeEach
    void setUp() {
        build(64);
    }

    private void build(final int maxOrders) {
        entryPool = new OrderEntryPool(maxOrders);
        statePool = new OrderStatePool(64);
        StopEntryPool stopEntryPool = new StopEntryPool(64);
        ArrayDequePool<StopEntry> stopDequePool = new ArrayDequePool<>(2, 8);
        StopList stopList = new StopList(64, 64, stopEntryPool, stopDequePool, 8);
        orderManager = new OrderManager(64, statePool, stopList);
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

    /// Two bid levels and one ask level: the book is at its limit.
    private void fillTheBookToItsLevelLimit() {
        process(MatchingCommandFixtures.limitBuy(1L, 10_000L, 100L));
        process(MatchingCommandFixtures.limitBuy(2L, 9_900L, 100L));
        process(MatchingCommandFixtures.limitSell(3L, 10_200L, 100L));
    }

    // ---------------------------------------------------------------- the defect

    @Test
    @DisplayName("new order at a new level when the book is at its limit is rejected and nothing is created for it")
    void newOrderAtANewLevelWhenTheBookIsAtItsLimitIsRejectedAndNothingIsCreatedForIt() {
        fillTheBookToItsLevelLimit();
        int statesFree = statePool.available();
        int entriesFree = entryPool.available();

        List<MatchingEvent> events = process(MatchingCommandFixtures.limitBuy(4L, 9_800L, 100L));

        assertThat(events).singleElement().satisfies(e -> {
            assertThat(e.orderId()).isEqualTo(4L);
            assertThat(e.execType()).isEqualTo(ExecType.REJECTED.wireValue());
            assertThat(e.refusalReason()).isEqualTo(RefusalReason.PRICE_LEVEL_LIMIT.wireValue());
            assertThat(e.isRequestRefusal()).as("the order itself is rejected").isFalse();
        });
        assertThat(orderManager.getState(4L)).as("no order state").isNull();
        assertThat(orderManager.liveOrderCount()).isEqualTo(3);
        assertThat(statePool.available()).as("order-state pool").isEqualTo(statesFree);
        assertThat(entryPool.available()).as("order-entry pool").isEqualTo(entriesFree);
        assertThat(engine.bids().orderCount() + engine.asks().orderCount()).as("book").isEqualTo(3);
    }

    @Test
    @DisplayName("the same is true on the other side and the venue keeps working afterwards")
    void theSameIsTrueOnTheOtherSideAndTheVenueKeepsWorkingAfterwards() {
        fillTheBookToItsLevelLimit();

        assertThat(process(MatchingCommandFixtures.limitSell(4L, 10_300L, 100L)))
                .singleElement().satisfies(e -> assertThat(e.execType()).isEqualTo(ExecType.REJECTED.wireValue()));

        // Cancelling an order frees its level; the same order is then accepted.
        process(MatchingCommandFixtures.cancel(2L));
        assertThat(process(MatchingCommandFixtures.limitSell(5L, 10_300L, 100L)))
                .anyMatch(e -> e.execType() == ExecType.NEW.wireValue());
        assertThat(orderManager.getState(5L)).isNotNull();
    }

    // ---------------------------------------------------------------- unaffected orders

    @Test
    @DisplayName("order at an existing level is accepted at the limit")
    void orderAtAnExistingLevelIsAcceptedAtTheLimit() {
        fillTheBookToItsLevelLimit();

        List<MatchingEvent> events = process(MatchingCommandFixtures.limitBuy(4L, 9_900L, 50L));

        assertThat(events).anyMatch(e -> e.execType() == ExecType.NEW.wireValue());
        assertThat(orderManager.getState(4L)).isNotNull();
    }

    @Test
    @DisplayName("order that fills completely on entry is unaffected by the limit")
    void orderThatFillsCompletelyOnEntryIsUnaffectedByTheLimit() {
        fillTheBookToItsLevelLimit();

        // Buys all of the ask at 10,200 from a price that has no level: it never rests.
        List<MatchingEvent> events = process(MatchingCommandFixtures.limitBuy(4L, 10_250L, 100L));

        assertThat(events).anyMatch(e -> e.orderId() == 4L && e.execType() == ExecType.FILL.wireValue()
                && e.leavesQuantity() == 0);
        assertThat(events).noneMatch(e -> e.execType() == ExecType.REJECTED.wireValue());
        assertThat(orderManager.getState(4L)).as("filled and gone").isNull();
    }

    @Test
    @DisplayName("orders that never rest are not checked against the limit")
    void ordersThatNeverRestAreNotCheckedAgainstTheLimit() {
        fillTheBookToItsLevelLimit();

        // IOC at a new price that does not cross: cancelled as an IOC is, not rejected.
        assertThat(process(MatchingCommandFixtures.iocBuy(4L, 9_800L, 100L)))
                .noneMatch(e -> e.execType() == ExecType.REJECTED.wireValue())
                .anyMatch(e -> e.execType() == ExecType.CANCELLED.wireValue());
        // Market order: trades.
        assertThat(process(MatchingCommandFixtures.marketBuy(5L, 50L)))
                .anyMatch(e -> e.orderId() == 5L && e.fillQuantity() == 50L);
    }

    @Test
    @DisplayName("order whose fills free a level rests its remainder there")
    void orderWhoseFillsFreeALevelRestsItsRemainderThere() {
        fillTheBookToItsLevelLimit();

        // Takes the whole ask level (freeing it) and rests 50 at a new bid level.
        List<MatchingEvent> events = process(MatchingCommandFixtures.limitBuy(4L, 10_250L, 150L));

        assertThat(events).noneMatch(e -> e.execType() == ExecType.REJECTED.wireValue()
                || e.execType() == ExecType.CANCELLED.wireValue());
        assertThat(orderManager.getState(4L)).isNotNull();
        assertThat(orderManager.getState(4L).leavesQty()).isEqualTo(50L);
        assertThat(engine.bids().bestPrice()).isEqualTo(10_250L);
    }

    @Test
    @DisplayName("order that trades but frees no level keeps its fills and its remainder is cancelled with the reason")
    void orderThatTradesButFreesNoLevelKeepsItsFillsAndItsRemainderIsCancelledWithTheReason() {
        // One bid level holding an ordinary order and one that only trades 100 at a time, and
        // two ask levels: the book is at its limit.
        process(MatchingCommandFixtures.limitBuy(1L, 10_000L, 100L));
        process(MatchingCommandFixtures.minQtyLimitBuy(5L, 10_000L, 100L, 100L));
        process(MatchingCommandFixtures.limitSell(2L, 10_200L, 100L));
        process(MatchingCommandFixtures.limitSell(3L, 10_300L, 100L));

        // Sells 150 at 9,950: 100 trades with order 1; the other 50 is too small for order 5,
        // so the bid level stays, and there is no level to rest the remainder at 9,950.
        List<MatchingEvent> events = process(MatchingCommandFixtures.limitSell(4L, 9_950L, 150L));

        assertThat(events).anyMatch(e -> e.orderId() == 4L && e.fillQuantity() == 100L);
        assertThat(events).anyMatch(e -> e.orderId() == 4L
                && e.execType() == ExecType.CANCELLED.wireValue()
                && e.leavesQuantity() == 0L // T-0227: a cancelled order has nothing left open
                && e.refusalReason() == RefusalReason.PRICE_LEVEL_LIMIT.wireValue()
                && !e.isRequestRefusal());
        assertThat(events).noneMatch(e -> e.execType() == ExecType.REJECTED.wireValue());
        assertThat(orderManager.getState(4L)).as("the order is finished").isNull();
        assertThat(engine.asks().orderCount()).as("nothing of it rests").isEqualTo(2);
    }

    // ---------------------------------------------------------------- order capacity

    @Test
    @DisplayName("new order when no order slot is free is rejected with the capacity reason")
    void newOrderWhenNoOrderSlotIsFreeIsRejectedWithTheCapacityReason() {
        build(2);
        process(MatchingCommandFixtures.limitBuy(1L, 10_000L, 100L));
        process(MatchingCommandFixtures.limitBuy(2L, 10_000L, 100L));
        int statesFree = statePool.available();

        List<MatchingEvent> events = process(MatchingCommandFixtures.limitBuy(3L, 10_000L, 100L));

        assertThat(events).singleElement().satisfies(e -> {
            assertThat(e.execType()).isEqualTo(ExecType.REJECTED.wireValue());
            assertThat(e.refusalReason()).isEqualTo(RefusalReason.ORDER_CAPACITY.wireValue());
        });
        assertThat(orderManager.getState(3L)).isNull();
        assertThat(statePool.available()).isEqualTo(statesFree);
    }

    // ---------------------------------------------------------------- stop orders

    @Test
    @DisplayName("stop order at a new stop price when the stop list is full is rejected")
    void stopOrderAtANewStopPriceWhenTheStopListIsFullIsRejected() {
        // The stop list here holds two stop-price levels.
        process(MatchingCommandFixtures.stopBuy(1L, 10_500L, 10L));
        process(MatchingCommandFixtures.stopBuy(2L, 10_600L, 10L));
        int statesFree = statePool.available();

        assertThatCode(() -> process(MatchingCommandFixtures.stopBuy(3L, 10_700L, 10L)))
                .doesNotThrowAnyException();
        List<MatchingEvent> events = process(MatchingCommandFixtures.stopBuy(4L, 10_800L, 10L));

        assertThat(events).singleElement().satisfies(e -> {
            assertThat(e.execType()).isEqualTo(ExecType.REJECTED.wireValue());
            assertThat(e.refusalReason()).isEqualTo(RefusalReason.PRICE_LEVEL_LIMIT.wireValue());
        });
        assertThat(orderManager.getState(4L)).isNull();
        assertThat(statePool.available()).isEqualTo(statesFree);
        // An existing stop price is still accepted.
        assertThat(process(MatchingCommandFixtures.stopBuy(5L, 10_500L, 10L)))
                .anyMatch(e -> e.execType() == ExecType.NEW.wireValue());
    }

    // ---------------------------------------------------------------- replay

    @Test
    @DisplayName("replaying the same commands reproduces the rejection without throwing")
    void replayingTheSameCommandsReproducesTheRejectionWithoutThrowing() {
        List<String> first = runScript();
        build(64);
        List<String> replayed = runScript();

        assertThat(replayed).isEqualTo(first);
        assertThat(first).contains(
                "4:" + ExecType.REJECTED.wireValue() + ":" + RefusalReason.PRICE_LEVEL_LIMIT.wireValue());
    }

    private List<String> runScript() {
        List<String> trace = new ArrayList<>();
        MutableMatchingCommand[] script = {
            MatchingCommandFixtures.limitBuy(1L, 10_000L, 100L),
            MatchingCommandFixtures.limitBuy(2L, 9_900L, 100L),
            MatchingCommandFixtures.limitSell(3L, 10_200L, 100L),
            MatchingCommandFixtures.limitBuy(4L, 9_800L, 100L),
            MatchingCommandFixtures.cancel(2L),
            MatchingCommandFixtures.limitBuy(5L, 9_800L, 100L),
        };
        for (final MutableMatchingCommand command : script) {
            for (final MatchingEvent e : process(command)) {
                trace.add(e.orderId() + ":" + e.execType() + ":" + e.refusalReason());
            }
        }
        return trace;
    }

    private List<MatchingEvent> process(final MutableMatchingCommand command) {
        return new ArrayList<>(orderManager.process(command, engine));
    }
}
