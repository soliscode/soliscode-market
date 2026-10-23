package com.soliscode.market.session;

import org.junit.jupiter.api.Test;

import com.soliscode.market.api.OrderContext;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0271 — the session layer keeps closed orders for a retention, not for the life of the
/// process: a closed order's context for the first window, its `ClOrdID` for the second, each
/// bounded by a time and a count.
final class OrderContextStoreRetentionTest {

    @Test
    void aClosedOrdersContext_thenItsClOrdId_areReleased_afterTheirWindows() {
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
    void theCountsBoundWhatIsKept_whateverTheTime() {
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
    void anOpenOrder_isNeverReleased() {
        OrderContextStore store = new OrderContextStore();
        store.retention(0L, 0, 0L, 0);
        store.put(context(1L, "C-1"));
        store.expire(Long.MAX_VALUE);
        assertThat(store.get(1L)).isNotNull();
        assertThat(store.isClOrdIdUsed("C-1")).isTrue();
    }

    @Test
    void aClOrdIdReusedAfterItsRelease_isNotForgottenWithTheOldOrder() {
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
    void aRefusedRequestsClOrdId_isKeptAndReleasedWithTheOrders() {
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
    void aRefusedRequestsClOrdId_goesWithARemovedOrder() {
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
