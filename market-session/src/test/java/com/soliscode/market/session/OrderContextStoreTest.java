package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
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
    void should_returnNull_when_orderIdNotFound() {
        assertThat(store.get(999L)).isNull();
    }

    @Test
    void should_storeAndRetrieve_when_putAndGetCalled() {
        MutableOrderContext ctx = makeCtx(1L, "CL-001", 1);
        store.put(ctx);
        assertThat(store.get(1L)).isSameAs(ctx);
    }

    @Test
    void should_lookupByClOrdId_when_stored() {
        MutableOrderContext ctx = makeCtx(42L, "ORD-042", 1);
        store.put(ctx);
        assertThat(store.lookupByClOrdId("ORD-042")).isEqualTo(42L);
    }

    @Test
    void should_returnNegativeOne_when_clOrdIdNotFound() {
        assertThat(store.getOrderIdByClOrdId("UNKNOWN")).isEqualTo(-1L);
    }

    @Test
    void should_indicateClOrdIdUsed_when_orderStored() {
        MutableOrderContext ctx = makeCtx(1L, "CLORD-1", 1);
        store.put(ctx);
        assertThat(store.isClOrdIdUsed("CLORD-1")).isTrue();
    }

    @Test
    void should_indicateClOrdIdNotUsed_when_neverStored() {
        assertThat(store.isClOrdIdUsed("NEVER-USED")).isFalse();
    }

    @Test
    void should_removeOrder_when_removeCalled() {
        MutableOrderContext ctx = makeCtx(5L, "ORD-5", 1);
        store.put(ctx);
        store.remove(5L);
        assertThat(store.get(5L)).isNull();
    }

    @Test
    void should_countNonTerminal_correctly() {
        // Session 1 has 2 open orders
        MutableOrderContext ctx1 = makeCtx(1L, "A", 1);
        MutableOrderContext ctx2 = makeCtx(2L, "B", 1);
        // Session 2 has 1 open order
        MutableOrderContext ctx3 = makeCtx(3L, "C", 2);
        store.put(ctx1);
        store.put(ctx2);
        store.put(ctx3);

        assertThat(store.countNonTerminal(1)).isEqualTo(2);
        assertThat(store.countNonTerminal(2)).isEqualTo(1);
        assertThat(store.countNonTerminal(3)).isEqualTo(0);
    }

    @Test
    void should_updateClOrdIdIndex_when_updateClOrdIdCalled() {
        MutableOrderContext ctx = makeCtx(10L, "OLD-ID", 1);
        store.put(ctx);

        store.updateClOrdId(10L, "NEW-ID");

        // New clOrdId should resolve
        assertThat(store.lookupByClOrdId("NEW-ID")).isEqualTo(10L);
        // Old clOrdId should no longer resolve
        assertThat(store.lookupByClOrdId("OLD-ID")).isNull();
    }

    @Test
    void should_overwriteExistingEntry_when_putCalledTwice() {
        MutableOrderContext ctx1 = makeCtx(7L, "ORIG", 1);
        MutableOrderContext ctx2 = makeCtx(7L, "ORIG", 1);
        store.put(ctx1);
        store.put(ctx2);
        assertThat(store.get(7L)).isSameAs(ctx2);
    }

    @Test
    void should_returnZero_countNonTerminal_when_orderCancelled() {
        MutableOrderContext ctx = makeCtx(1L, "ORD-1", 1);
        store.put(ctx);
        // Simulate cancellation by draining leavesQty
        // fills entirely
        ctx.addFill(100L, 10000L);
        assertThat(store.countNonTerminal(1)).isEqualTo(0);
    }

    @Test
    void enumerateOpenOrders_visitsOnlyMatchingSessionsActiveOrders() {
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
        store.enumerateOpenOrders(1, ctx -> visited.add(ctx.orderId()));

        assertThat(visited).containsExactlyInAnyOrder(101L, 102L);
    }

    @Test
    void enumerateOpenOrders_invokesConsumerZeroTimes_when_sessionHasNoOrders() {
        store.put(makeCtx(1L, "X", 1));

        List<Long> visited = new ArrayList<>();
        store.enumerateOpenOrders(99, ctx -> visited.add(ctx.orderId()));

        assertThat(visited).isEmpty();
    }

    @Test
    void enumerateOpenOrders_returnsLiveContextReferences_notCopies() {
        // The consumer receives the live MutableOrderContext, so callers
        // can read fields directly without dereferencing through the store.
        MutableOrderContext ctx = makeCtx(1L, "ORD-1", 1);
        store.put(ctx);

        store.enumerateOpenOrders(1, visited ->
                assertThat(visited).isSameAs(ctx));
    }

    @Test
    void contains_returnsTrue_whenPresent() {
        store.put(makeCtx(5L, "X", 1));
        assertThat(store.contains(5L)).isTrue();
    }

    @Test
    void contains_returnsFalse_whenAbsent() {
        assertThat(store.contains(999L)).isFalse();
    }

    @Test
    void size_reflectsStoredCount() {
        assertThat(store.size()).isEqualTo(0);
        store.put(makeCtx(1L, "A", 1));
        store.put(makeCtx(2L, "B", 1));
        assertThat(store.size()).isEqualTo(2);
    }

    @Test
    void reset_clearsAllEntries() {
        store.put(makeCtx(1L, "A", 1));
        store.put(makeCtx(2L, "B", 1));
        store.reset();
        assertThat(store.size()).isEqualTo(0);
        assertThat(store.get(1L)).isNull();
        assertThat(store.lookupByClOrdId("A")).isNull();
    }

    @Test
    void orderIdsByTimeInForce_returnsMatchingActiveOrders() {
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
    void snapshotOpenOrderCount_matchesCountNonTerminal() {
        store.put(makeCtx(1L, "A", 1));
        store.put(makeCtx(2L, "B", 1));
        assertThat(store.snapshotOpenOrderCount(1)).isEqualTo(2);
    }

    @Test
    void updateClOrdId_withUnknownOrderId_isNoOp() {
        store.updateClOrdId(999L, "NEW-ID");
        assertThat(store.lookupByClOrdId("NEW-ID")).isNull();
    }

    @Test
    void replay_isNoOp_whenNoLogWriterSet() {
        store.put(makeCtx(1L, "A", 1));
        store.replay(); // must not throw
        assertThat(store.size()).isEqualTo(1);
    }

    @Test
    void remove_isNoOp_whenOrderIdAbsent() {
        store.remove(999L); // must not throw
        assertThat(store.size()).isEqualTo(0);
    }
}
