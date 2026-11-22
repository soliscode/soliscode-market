/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.OrderContext;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0271 — the session layer keeps closed orders for a retention, not for the life of the
/// process: a closed order's context for the first window, its `ClOrdID` for the second, each
/// bounded by a time and a count.
final class OrderContextStoreRetentionTest {

    @Test
    @DisplayName("a closed orders context then its cl ord id are released after their windows")
    void aClosedOrdersContextThenItsClOrdIdAreReleasedAfterTheirWindows() {
        OrderContextStore store = new OrderContextStore();
        store.retention(1_000L, 100, 5_000L, 100);
        MutableOrderContext ctx = context(1L, "C-1");
        store.put(ctx);

        store.closed(ctx, 10_000L);
        store.closed(ctx, 10_500L); // once only
        assertThat(store.closedContexts()).isEqualTo(1);
        assertThat(store.expire(10_999L)).as("within the context retention").isZero();
        assertThat(store.get(1L)).isNotNull();

        assertThat(store.expire(11_000L)).isEqualTo(1);
        assertThat(store.get(1L)).as("context released").isNull();
        assertThat(store.isClOrdIdUsed("C-1")).as("ClOrdID kept: a new order with it is a duplicate").isTrue();
        assertThat(store.getOrderIdByClOrdId("C-1")).as("a cancel of it is answered too late").isEqualTo(1L);
        assertThat(store.retiredClOrdIds()).isEqualTo(1);

        store.expire(14_999L);
        assertThat(store.isClOrdIdUsed("C-1")).isTrue();
        store.expire(15_000L);
        assertThat(store.isClOrdIdUsed("C-1")).as("ClOrdID released: it may be used again").isFalse();
        assertThat(store.getOrderIdByClOrdId("C-1")).as("a cancel of it is answered unknown order").isEqualTo(-1L);
        assertThat(store.retiredClOrdIds()).isZero();
    }

    @Test
    @DisplayName("the counts bound what is kept whatever the time")
    void theCountsBoundWhatIsKeptWhateverTheTime() {
        OrderContextStore store = new OrderContextStore();
        store.retention(60_000L, 10, 600_000L, 20);
        for (long id = 1; id <= 1_000; id++) {
            MutableOrderContext ctx = context(id, "C-" + id);
            store.put(ctx);
            store.closed(ctx, 0L);
            store.expire(0L);
        }
        assertThat(store.closedContexts()).isEqualTo(10);
        assertThat(store.size()).isEqualTo(10);
        assertThat(store.retiredClOrdIds()).isEqualTo(20);
        assertThat(store.isClOrdIdUsed("C-1000")).isTrue();
        assertThat(store.isClOrdIdUsed("C-975")).isTrue();
        assertThat(store.isClOrdIdUsed("C-960")).isFalse();
    }

    @Test
    @DisplayName("an open order is never released")
    void anOpenOrderIsNeverReleased() {
        OrderContextStore store = new OrderContextStore();
        store.retention(0L, 0, 0L, 0);
        store.put(context(1L, "C-1"));
        store.expire(Long.MAX_VALUE);
        assertThat(store.get(1L)).isNotNull();
        assertThat(store.isClOrdIdUsed("C-1")).isTrue();
    }

    /// T-0402: after a restart each closed order held is registered once, an open one never.
    @Test
    @DisplayName("closed on restart registers the closed orders once and leaves the open ones")
    void closedOnRestartRegistersTheClosedOrdersOnceAndLeavesTheOpenOnes() {
        OrderContextStore store = new OrderContextStore();
        store.retention(1_000L, 100, 5_000L, 100);
        MutableOrderContext open = context(1L, "C-1");
        MutableOrderContext rejected = context(2L, "C-2");
        rejected.setClosedStatus(MutableOrderContext.CLOSED_REJECTED);
        MutableOrderContext filled = context(3L, "C-3");
        filled.addFill(100L, 100_0000L);
        MutableOrderContext live = context(4L, "C-4");
        live.setClosedStatus(MutableOrderContext.CLOSED_CANCELLED);
        store.put(open);
        store.put(rejected);
        store.put(filled);
        store.put(live);
        store.closed(live, 9_000L); // the live route registered it first

        assertThat(store.closedOnRestart(10_000L)).isEqualTo(2);
        assertThat(store.closedOnRestart(10_500L)).as("once only").isZero();
        assertThat(store.expire(10_999L)).as("the live one's retention").isEqualTo(1);
        assertThat(store.expire(11_000L)).isEqualTo(2);
        assertThat(store.get(1L)).as("the open order kept").isNotNull();
        assertThat(store.size()).isEqualTo(1);
    }

    @Test
    @DisplayName("a cl ord id reused after its release is not forgotten with the old order")
    void aClOrdIdReusedAfterItsReleaseIsNotForgottenWithTheOldOrder() {
        OrderContextStore store = new OrderContextStore();
        store.retention(0L, 0, 1_000L, 100);
        MutableOrderContext first = context(1L, "C-1");
        store.put(first);
        store.closed(first, 0L);
        store.expire(0L);
        store.expire(1_000L); // C-1 released
        MutableOrderContext second = context(2L, "C-1");
        store.put(second);
        store.expire(5_000L);
        assertThat(store.getOrderIdByClOrdId("C-1")).isEqualTo(2L);
    }

    /// T-0274: a refused request's `ClOrdID` stays the order's as long as the order's own does;
    /// only the latest is kept.
    @Test
    @DisplayName("a refused requests cl ord id is kept and released with the orders")
    void aRefusedRequestsClOrdIdIsKeptAndReleasedWithTheOrders() {
        OrderContextStore store = new OrderContextStore();
        store.retention(1_000L, 100, 5_000L, 100);
        MutableOrderContext ctx = context(1L, "C-1");
        store.put(ctx);
        refuse(store, ctx, "C-2");
        refuse(store, ctx, "C-3");
        assertThat(store.getOrderIdByClOrdId("C-1")).isEqualTo(1L);
        assertThat(store.getOrderIdByClOrdId("C-2")).as("an earlier refused one is forgotten").isEqualTo(-1L);
        assertThat(store.getOrderIdByClOrdId("C-3")).isEqualTo(1L);

        store.closed(ctx, 10_000L);
        store.expire(11_000L);
        assertThat(store.getOrderIdByClOrdId("C-3")).as("kept after the context").isEqualTo(1L);
        store.expire(15_000L);
        assertThat(store.isClOrdIdUsed("C-1")).isFalse();
        assertThat(store.isClOrdIdUsed("C-3")).as("released with the order's").isFalse();
    }

    @Test
    @DisplayName("a refused requests cl ord id goes with a removed order")
    void aRefusedRequestsClOrdIdGoesWithARemovedOrder() {
        OrderContextStore store = new OrderContextStore();
        MutableOrderContext ctx = context(1L, "C-1");
        store.put(ctx);
        refuse(store, ctx, "C-2");
        store.remove(1L);
        assertThat(store.isClOrdIdUsed("C-2")).isFalse();
    }

    private static void refuse(final OrderContextStore store, final MutableOrderContext ctx, final String clOrdId) {
        ctx.beginRequest(true, clOrdId);
        store.updateClOrdId(ctx.orderId(), clOrdId);
        MutableOrderContext.PendingRequest request = ctx.pendingRequest();
        assertThat(request).isNotNull();
        store.restoreAfterRefusal(ctx.orderId(), request);
    }

    private static MutableOrderContext context(final long orderId, final String clOrdId) {
        OrderContext immutable = new OrderContext(orderId, clOrdId, 1, 7, 1, 2, 1, 100_0000L, 100L,
                0L, 0L, 1, 1, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        return new MutableOrderContext(immutable, "AAPL", "ACC", "TESTOE1");
    }
}
