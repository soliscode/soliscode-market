/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.OrderContext;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class OrderContextStoreTest {

    private OrderContextStore store;

    private MutableOrderContext makeCtx(final long orderId, final String clOrdId, final int sessionId) {
        OrderContext immutable = new OrderContext(
                orderId, clOrdId, 1, sessionId, 0, 0, 0,
                10000L, 100L, 0L, 0L, 1, 1, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        return new MutableOrderContext(immutable, "AAPL", null);
    }

    @BeforeEach
    void setUp() {
        store = new OrderContextStore();
    }

    @Test
    @DisplayName("should return null when order id not found")
    void shouldReturnNullWhenOrderIdNotFound() {
        assertThat(store.get(999L)).isNull();
    }

    @Test
    @DisplayName("should store and retrieve when put and get called")
    void shouldStoreAndRetrieveWhenPutAndGetCalled() {
        MutableOrderContext ctx = makeCtx(1L, "CL-001", 1);
        store.put(ctx);
        assertThat(store.get(1L)).isSameAs(ctx);
    }

    @Test
    @DisplayName("should lookup by cl ord id when stored")
    void shouldLookupByClOrdIdWhenStored() {
        MutableOrderContext ctx = makeCtx(42L, "ORD-042", 1);
        store.put(ctx);
        assertThat(store.lookupByClOrdId("ORD-042")).isEqualTo(42L);
    }

    @Test
    @DisplayName("should return negative one when cl ord id not found")
    void shouldReturnNegativeOneWhenClOrdIdNotFound() {
        assertThat(store.getOrderIdByClOrdId("UNKNOWN")).isEqualTo(-1L);
    }

    @Test
    @DisplayName("should indicate cl ord id used when order stored")
    void shouldIndicateClOrdIdUsedWhenOrderStored() {
        MutableOrderContext ctx = makeCtx(1L, "CLORD-1", 1);
        store.put(ctx);
        assertThat(store.isClOrdIdUsed("CLORD-1")).isTrue();
    }

    @Test
    @DisplayName("should indicate cl ord id not used when never stored")
    void shouldIndicateClOrdIdNotUsedWhenNeverStored() {
        assertThat(store.isClOrdIdUsed("NEVER-USED")).isFalse();
    }

    @Test
    @DisplayName("should remove order when remove called")
    void shouldRemoveOrderWhenRemoveCalled() {
        MutableOrderContext ctx = makeCtx(5L, "ORD-5", 1);
        store.put(ctx);
        store.remove(5L);
        assertThat(store.get(5L)).isNull();
    }

    @Test
    @DisplayName("should count non terminal correctly")
    void shouldCountNonTerminalCorrectly() {
        // Session 1 has 2 open orders
        MutableOrderContext ctx1 = makeCtx(1L, "A", 1);
        MutableOrderContext ctx2 = makeCtx(2L, "B", 1);
        // Session 2 has 1 open order
        MutableOrderContext ctx3 = makeCtx(3L, "C", 2);
        store.put(ctx1);
        store.put(ctx2);
        store.put(ctx3);

        assertThat(store.countNonTerminal(1, null)).isEqualTo(2);
        assertThat(store.countNonTerminal(2, null)).isEqualTo(1);
        assertThat(store.countNonTerminal(3, null)).isEqualTo(0);
    }

    @Test
    @DisplayName("should update cl ord id index when update cl ord id called")
    void shouldUpdateClOrdIdIndexWhenUpdateClOrdIdCalled() {
        MutableOrderContext ctx = makeCtx(10L, "OLD-ID", 1);
        store.put(ctx);

        store.updateClOrdId(10L, "NEW-ID");

        // New clOrdId should resolve
        assertThat(store.lookupByClOrdId("NEW-ID")).isEqualTo(10L);
        // Old clOrdId should no longer resolve
        assertThat(store.lookupByClOrdId("OLD-ID")).isNull();
    }

    @Test
    @DisplayName("should overwrite existing entry when put called twice")
    void shouldOverwriteExistingEntryWhenPutCalledTwice() {
        MutableOrderContext ctx1 = makeCtx(7L, "ORIG", 1);
        MutableOrderContext ctx2 = makeCtx(7L, "ORIG", 1);
        store.put(ctx1);
        store.put(ctx2);
        assertThat(store.get(7L)).isSameAs(ctx2);
    }

    @Test
    @DisplayName("should return zero count non terminal when order cancelled")
    void shouldReturnZeroCountNonTerminalWhenOrderCancelled() {
        MutableOrderContext ctx = makeCtx(1L, "ORD-1", 1);
        store.put(ctx);
        // Simulate cancellation by draining leavesQty
        // fills entirely
        ctx.addFill(100L, 10000L);
        assertThat(store.countNonTerminal(1, null)).isEqualTo(0);
    }

    @Test
    @DisplayName("enumerate open orders visits only matching sessions active orders")
    void enumerateOpenOrdersVisitsOnlyMatchingSessionsActiveOrders() {
        // Session 1 has 2 open + 1 filled; session 2 has 1 open. The
        // accessor must visit only session 1's two open orders.
        MutableOrderContext open1  = makeCtx(101L, "S1-A", 1);
        MutableOrderContext open2  = makeCtx(102L, "S1-B", 1);
        MutableOrderContext filled = makeCtx(103L, "S1-C", 1);
        MutableOrderContext other  = makeCtx(201L, "S2-A", 2);
        store.put(open1);
        store.put(open2);
        store.put(filled);
        store.put(other);
        // Drain `filled` so leavesQty == 0
        filled.addFill(100L, 10000L);

        List<Long> visited = new ArrayList<>();
        store.enumerateOpenOrders(1, null, ctx -> visited.add(ctx.orderId()));

        assertThat(visited).containsExactlyInAnyOrder(101L, 102L);
    }

    @Test
    @DisplayName("T-0451: an order reported cancelled, expired or rejected is not open, though it keeps its leaves")
    void anOrderReportedClosedIsNotOpenThoughItKeepsItsLeaves() {
        MutableOrderContext open = participantCtx(301L, "OPEN");
        MutableOrderContext cancelled = participantCtx(302L, "CXL");
        MutableOrderContext expired = participantCtx(303L, "EXP");
        MutableOrderContext rejected = participantCtx(304L, "REJ");
        store.put(open);
        store.put(cancelled);
        store.put(expired);
        store.put(rejected);
        cancelled.setClosedStatus(MutableOrderContext.CLOSED_CANCELLED);
        expired.setClosedStatus(MutableOrderContext.CLOSED_EXPIRED);
        rejected.setClosedStatus(MutableOrderContext.CLOSED_REJECTED);
        // the closed orders' contexts are kept for the retention, with their leaves (T-0271)
        store.closed(cancelled, 0L);
        assertThat(cancelled.leavesQty()).isPositive();

        List<Long> bySession = new ArrayList<>();
        store.enumerateOpenOrders(1, "FIRM1", ctx -> bySession.add(ctx.orderId()));
        List<Long> byParticipant = new ArrayList<>();
        // a restarted participant's new session id: matched by its CompID (T-0148)
        store.enumerateOpenOrders(99, "FIRM1", ctx -> byParticipant.add(ctx.orderId()));

        assertThat(bySession).containsExactly(301L);
        assertThat(byParticipant).containsExactly(301L);
        assertThat(store.countNonTerminal(1, "FIRM1")).isEqualTo(1);
        assertThat(store.countNonTerminal(99, "FIRM1")).isEqualTo(1);
        assertThat(store.countNonTerminal(1, "FIRM1")).isEqualTo(1);
        assertThat(store.orderIdsByTimeInForce(0)).containsExactly(301L);
    }

    private static MutableOrderContext participantCtx(final long orderId, final String clOrdId) {
        OrderContext immutable = new OrderContext(
                orderId, clOrdId, 1, 1, 0, 0, 0,
                10000L, 100L, 0L, 0L, 1, 1, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        return new MutableOrderContext(immutable, "AAPL", null, "FIRM1");
    }

    @Test
    @DisplayName("enumerate open orders invokes consumer zero times when session has no orders")
    void enumerateOpenOrdersInvokesConsumerZeroTimesWhenSessionHasNoOrders() {
        store.put(makeCtx(1L, "X", 1));

        List<Long> visited = new ArrayList<>();
        store.enumerateOpenOrders(99, null, ctx -> visited.add(ctx.orderId()));

        assertThat(visited).isEmpty();
    }

    @Test
    @DisplayName("enumerate open orders returns live context references not copies")
    void enumerateOpenOrdersReturnsLiveContextReferencesNotCopies() {
        // The consumer receives the live MutableOrderContext, so callers
        // can read fields directly without dereferencing through the store.
        MutableOrderContext ctx = makeCtx(1L, "ORD-1", 1);
        store.put(ctx);

        store.enumerateOpenOrders(1, null, visited ->
                assertThat(visited).isSameAs(ctx));
    }

    @Test
    @DisplayName("contains returns true when present")
    void containsReturnsTrueWhenPresent() {
        store.put(makeCtx(5L, "X", 1));
        assertThat(store.contains(5L)).isTrue();
    }

    @Test
    @DisplayName("contains returns false when absent")
    void containsReturnsFalseWhenAbsent() {
        assertThat(store.contains(999L)).isFalse();
    }

    @Test
    @DisplayName("size reflects stored count")
    void sizeReflectsStoredCount() {
        assertThat(store.size()).isEqualTo(0);
        store.put(makeCtx(1L, "A", 1));
        store.put(makeCtx(2L, "B", 1));
        assertThat(store.size()).isEqualTo(2);
    }

    @Test
    @DisplayName("reset clears all entries")
    void resetClearsAllEntries() {
        store.put(makeCtx(1L, "A", 1));
        store.put(makeCtx(2L, "B", 1));
        store.reset();
        assertThat(store.size()).isEqualTo(0);
        assertThat(store.get(1L)).isNull();
        assertThat(store.lookupByClOrdId("A")).isNull();
    }

    @Test
    @DisplayName("order ids by time in force returns matching active orders")
    void orderIdsByTimeInForceReturnsMatchingActiveOrders() {
        // TimeInForce=0 (DAY) — leavesQty > 0
        store.put(makeCtx(1L, "A", 1));
        // TimeInForce=0, but filled
        MutableOrderContext filled = makeCtx(2L, "B", 1);
        filled.addFill(100L, 10000L);
        store.put(filled);
        // TimeInForce=1 (GTC) — different TIF
        OrderContext immutableGtc = new OrderContext(
                3L, "C", 1, 1, 0, 0, 1 /* GTC */,
                10000L, 100L, 0L, 0L, 0, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        store.put(new MutableOrderContext(immutableGtc, "AAPL", null));

        List<Long> dayOrders = store.orderIdsByTimeInForce(0);
        assertThat(dayOrders).containsExactly(1L);
    }

    @Test
    @DisplayName("snapshot open order count matches count non terminal")
    void snapshotOpenOrderCountMatchesCountNonTerminal() {
        store.put(makeCtx(1L, "A", 1));
        store.put(makeCtx(2L, "B", 1));
        assertThat(store.countNonTerminal(1, null)).isEqualTo(2);
    }

    @Test
    @DisplayName("update cl ord id with unknown order id is no op")
    void updateClOrdIdWithUnknownOrderIdIsNoOp() {
        store.updateClOrdId(999L, "NEW-ID");
        assertThat(store.lookupByClOrdId("NEW-ID")).isNull();
    }

    @Test
    @DisplayName("replay is no op when no log writer set")
    void replayIsNoOpWhenNoLogWriterSet() {
        store.put(makeCtx(1L, "A", 1));
        store.replay(); // must not throw
        assertThat(store.size()).isEqualTo(1);
    }

    @Test
    @DisplayName("remove is no op when order id absent")
    void removeIsNoOpWhenOrderIdAbsent() {
        store.remove(999L); // must not throw
        assertThat(store.size()).isEqualTo(0);
    }

    @Test
    @DisplayName("T-0182: open orders by participant leaves out closed orders, filled ones and those with no CompID")
    void openOrdersByParticipantLeavesOutClosedOrders() {
        OrderContextStore orders = new OrderContextStore();
        for (int id = 1; id <= 7; id++) {
            orders.put(participantOrder(id, id == 7 ? null : id == 6 ? "A" : "B"));
        }
        Objects.requireNonNull(orders.get(1L)).setClosedStatus(MutableOrderContext.CLOSED_CANCELLED);
        Objects.requireNonNull(orders.get(2L)).setClosedStatus(MutableOrderContext.CLOSED_EXPIRED);
        Objects.requireNonNull(orders.get(3L)).addFill(100L, 10_000L);
        Objects.requireNonNull(orders.get(4L)).addFill(40L, 10_000L);

        assertThat(orders.openOrdersByParticipant()).hasToString("{A=[6], B=[4, 5]}");
    }

    private static MutableOrderContext participantOrder(final long orderId, final @Nullable String compId) {
        return new MutableOrderContext(new OrderContext(orderId, "C-" + orderId, 1, 1, 0, 0, 0,
                10_000L, 100L, 0L, 0L, 0, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0), "AAPL", "ACC1",
                compId);
    }

    @Test
    @DisplayName("T-0182: an order with a CompID is that participant's alone, whatever the session number")
    void anOrderWithACompIdIsThatParticipantsAlone() {
        OrderContextStore orders = new OrderContextStore();
        orders.put(participantOrder(1L, "A")); // each of them has session number 1
        orders.put(participantOrder(2L, "B"));
        orders.put(participantOrder(3L, null));

        assertThat(openOrders(orders, 1, "A")).containsExactlyInAnyOrder(1L, 3L);
        assertThat(openOrders(orders, 1, "B")).containsExactlyInAnyOrder(2L, 3L);
        assertThat(openOrders(orders, 2, "A")).as("another number: after a restart or a reconnect")
                .containsExactly(1L);
        assertThat(openOrders(orders, 1, "C")).containsExactly(3L);
        assertThat(openOrders(orders, 1, null)).containsExactly(3L);
        assertThat(orders.countNonTerminal(2, "A")).isEqualTo(1);
        assertThat(orders.countNonTerminal(1, "C")).isEqualTo(1);
    }

    @Test
    @DisplayName("T-0182: a request finds its own participant's order by ClOrdID, and never another's")
    void aRequestFindsOnlyItsOwnParticipantsOrder() {
        OrderContextStore orders = new OrderContextStore();
        MutableOrderContext a = participantOrder(1L, "A");
        MutableOrderContext noCompId = participantOrder(3L, null);
        orders.put(a);
        orders.put(noCompId);
        String id = a.clOrdId();

        assertThat(orders.getOrderIdByClOrdId(id, 1, "A")).isEqualTo(1L);
        assertThat(orders.getOrderIdByClOrdId(id, 2, "A")).as("after a reconnect").isEqualTo(1L);
        assertThat(orders.getOrderIdByClOrdId(id, 1, "B")).as("with the saved number").isEqualTo(-1L);
        assertThat(orders.isAnothers(id, 1, "B")).isTrue();
        assertThat(orders.isAnothers(id, 2, "A")).isFalse();
        assertThat(orders.isAnothers("UNUSED", 1, "B")).isFalse();
        assertThat(orders.getOrderIdByClOrdId("UNUSED", 1, "A")).isEqualTo(-1L);
        assertThat(orders.getOrderIdByClOrdId(noCompId.clOrdId(), 1, "B")).as("no CompID: its number").isEqualTo(3L);
        assertThat(orders.getOrderIdByClOrdId(noCompId.clOrdId(), 2, "B")).isEqualTo(-1L);
    }

    private static List<Long> openOrders(final OrderContextStore orders, final int sessionId,
            final @Nullable String compId) {
        List<Long> found = new ArrayList<>();
        orders.enumerateOpenOrders(sessionId, compId, ctx -> found.add(ctx.orderId()));
        return found;
    }
}
