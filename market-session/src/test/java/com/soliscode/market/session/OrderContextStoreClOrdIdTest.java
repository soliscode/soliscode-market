/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.OrderContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/// T-0182: whose order a `ClOrdID` is, as requests are refused and orders are removed: one
/// participant's never takes another's live order's away.
@Tag("unit")
class OrderContextStoreClOrdIdTest {

    @TempDir
    Path dir;

    private final OrderContextStore store = new OrderContextStore();

    @Test
    @DisplayName("while a request is pending nobody else can have its order's earlier ClOrdID, and a refusal gives it "
            + "back; a confirmation frees it")
    void aPendingRequestReservesTheEarlierClOrdId() {
        for (final boolean refused : new boolean[] {true, false}) {
            OrderContextStore orders = new OrderContextStore();
            MutableOrderContext b = order(1L, "X", "B");
            orders.put(b);
            MutableOrderContext.PendingRequest pending = request(orders, b, "Z");

            assertThat(orders.isClOrdIdTaken("X", 1, "A")).as("another's D or G").isTrue();
            assertThat(orders.isAnothers("X", 1, "A")).as("another's F").isTrue();
            assertThat(orders.getOrderIdByClOrdId("X", 1, "A")).as("another's 41").isEqualTo(-1L);
            assertThat(orders.isClOrdIdTaken("X", 1, "B")).as("its own: as before").isFalse();
            assertThat(orders.isAnothers("X", 1, "B")).isFalse();
            assertThat(orders.getOrderIdByClOrdId("X", 1, "B")).isEqualTo(-1L);
            assertThat(orders.isClOrdIdUsed("X")).as("a resend of another's is not dropped for it").isFalse();

            if (refused) {
                orders.restoreRefused(1L, pending);
                assertThat(orders.getOrderIdByClOrdId("X", 1, "B")).isEqualTo(1L);
                assertThat(orders.isClOrdIdTaken("X", 1, "A")).as("before its end is recorded").isTrue();
            } else {
                b.clearPendingRequest(); // as its confirmation's report does
            }
            orders.requestEnded(1L, "Z", refused);
            assertThat(orders.isClOrdIdTaken("X", 1, "A")).as("refused=%s", refused).isEqualTo(refused);
            assertThat(orders.isAnothers("X", 1, "A")).isEqualTo(refused);
        }
    }

    @Test
    @DisplayName("a refusal does not take a ClOrdID that another participant's order has all the same")
    void aRefusalTakesNoClOrdIdFromAnother() {
        MutableOrderContext b = order(1L, "X", "B");
        store.put(b);
        MutableOrderContext.PendingRequest pending = request(store, b, "Z");
        store.put(order(2L, "X", "A")); // no check stopped it

        store.restoreAfterRefusal(1L, pending);

        assertThat(store.getOrderIdByClOrdId("X", 1, "A")).as("A's live order is found").isEqualTo(2L);
    }

    @Test
    @DisplayName("all through a refusal the refused request's own ClOrdID is taken, as it is before and after it")
    void aRefusedRequestsOwnClOrdIdIsNeverFree() {
        MutableOrderContext b = order(1L, "X", "B");
        store.put(b);
        MutableOrderContext.PendingRequest pending = request(store, b, "Z");
        List<Boolean> taken = new ArrayList<>();
        SessionJournal journal = mock(SessionJournal.class);
        doAnswer(call -> { // inside the refusal, as another thread's request could be
            taken.add(store.isClOrdIdTaken("Z", 1, "A"));
            taken.add(store.isAnothers("Z", 1, "A"));
            taken.add(store.isClOrdIdTaken("X", 1, "A"));
            return null;
        }).when(journal).onClOrdId(1L, "X");
        store.setJournal(journal);
        assertThat(store.isClOrdIdTaken("Z", 1, "A")).as("before").isTrue();

        store.restoreAfterRefusal(1L, pending);

        assertThat(taken).as("during: another's D or G, its F, and the earlier ClOrdID").containsExactly(true, true,
                true);
        assertThat(store.isClOrdIdTaken("Z", 1, "A")).as("after").isTrue();
        assertThat(store.isAnothers("Z", 1, "A")).isTrue();
        assertThat(store.getOrderIdByClOrdId("X", 1, "B")).isEqualTo(1L);
        assertThat(store.getOrderIdByClOrdId("Z", 1, "B")).as("T-0274: still the order's").isEqualTo(1L);
    }

    @Test
    @DisplayName("a refused request with its order's own ClOrdID, or another order's, records no refused one")
    void aRefusedClOrdIdThatIsNotTheOrdersAlone() {
        MutableOrderContext same = order(1L, "X", "B");
        store.put(same);
        store.restoreAfterRefusal(1L, request(store, same, "X"));
        assertThat(same.refusedClOrdId()).isNull();
        assertThat(store.getOrderIdByClOrdId("X", 1, "B")).isEqualTo(1L);

        MutableOrderContext other = order(2L, "Z", "B");
        store.put(other);
        MutableOrderContext.PendingRequest pending = request(store, same, "Y");
        store.updateClOrdId(2L, "Y"); // its own participant's other order takes the request's
        store.restoreAfterRefusal(1L, pending);
        assertThat(same.refusedClOrdId()).isNull();
        assertThat(store.getOrderIdByClOrdId("X", 1, "B")).isEqualTo(1L);
        assertThat(store.getOrderIdByClOrdId("Y", 1, "B")).as("still the other order's").isEqualTo(2L);
    }

    @Test
    @DisplayName("only the latest of an order's refused ClOrdIDs is kept")
    void onlyTheLatestRefusedClOrdIdIsKept() {
        MutableOrderContext b = order(1L, "X", "B");
        store.put(b);
        for (final String refused : List.of("Z1", "Z2")) {
            store.restoreAfterRefusal(1L, request(store, b, refused));
            assertThat(b.refusedClOrdId()).isEqualTo(refused);
            assertThat(store.getOrderIdByClOrdId(refused, 1, "B")).as(refused).isEqualTo(1L);
        }
        assertThat(store.isClOrdIdTaken("Z1", 1, "A")).as("an earlier refused one is let go").isFalse();
        assertThat(store.getOrderIdByClOrdId("X", 1, "B")).isEqualTo(1L);
    }

    @Test
    @DisplayName("a refusal after a later rename, with no ClOrdID, or of an order that is gone, takes none")
    void aRefusalThatHasNoClOrdIdToKeep() {
        MutableOrderContext b = order(1L, "X", "B");
        store.put(b);
        MutableOrderContext.PendingRequest pending = request(store, b, "Z");
        store.updateClOrdId(1L, "LATER");
        assertThat(store.restoreRefused(1L, pending)).isTrue();
        assertThat(store.getOrderIdByClOrdId("LATER", 1, "B")).isEqualTo(1L);
        assertThat(b.refusedClOrdId()).isNull();

        MutableOrderContext unnamed = order(2L, "W", "B");
        store.put(unnamed);
        store.restoreAfterRefusal(2L, request(store, unnamed, ""));
        assertThat(unnamed.refusedClOrdId()).isNull();
        assertThat(store.getOrderIdByClOrdId("W", 1, "B")).isEqualTo(2L);

        assertThat(store.restoreRefused(3L, pending)).isFalse();
    }

    @Test
    @DisplayName("a participant's orders can reserve one ClOrdID together, and each lets only its own go")
    void ordersCanReserveOneClOrdIdTogether() {
        MutableOrderContext first = order(1L, "X", "B");
        store.put(first);
        request(store, first, "Z1");
        MutableOrderContext second = order(2L, "X", "B"); // its own ClOrdID again
        store.put(second);
        request(store, second, "Z2");

        second.clearPendingRequest();
        store.requestEnded(2L, "Z2", false);
        assertThat(store.isClOrdIdTaken("X", 1, "A")).as("the first order's is left").isTrue();
        store.remove(1L);
        assertThat(store.isClOrdIdTaken("X", 1, "A")).as("a removed order reserves nothing").isFalse();
    }

    @Test
    @DisplayName("a request's end that is recorded late leaves its order's next request's reservation")
    void aLateEndLeavesTheNextRequestsReservation() {
        MutableOrderContext b = order(1L, "X", "B");
        store.put(b);
        MutableOrderContext.PendingRequest first = request(store, b, "Z");
        store.restoreRefused(1L, first);
        request(store, b, "Z"); // the same request again, before the first one's end is recorded

        store.requestEnded(1L, "Z", true);

        assertThat(store.isClOrdIdTaken("X", 1, "A")).isTrue();
    }

    @Test
    @DisplayName("a restart and a spare reserve a pending request's earlier ClOrdID, and let it go at its end")
    void aRestartAndASpareReserveIt() {
        for (final boolean refused : new boolean[] {true, false}) {
            try (OrderContextLogWriter log = new OrderContextLogWriter(dir.resolve("log" + refused).toString())) {
                OrderContextStore active = new OrderContextStore();
                active.setLogWriter(log);
                OrderContextStore spare = new OrderContextStore();
                active.put(order(1L, "X", "B"));
                spare.putReplica(order(1L, "X", "B"));
                MutableOrderContext b = Objects.requireNonNull(active.get(1L));
                MutableOrderContext.PendingRequest pending = request(active, b, "Z");
                spare.requestReplica(1L, Objects.requireNonNull(b.recordedRequest()));
                spare.clOrdIdReplica(1L, "Z");
                for (final OrderContextStore copy : List.of(replayed(log), spare)) {
                    assertThat(copy.getOrderIdByClOrdId("Z", 1, "B")).isEqualTo(1L);
                    assertThat(copy.isClOrdIdTaken("X", 1, "A")).as("another's D or G").isTrue();
                    assertThat(copy.isAnothers("X", 1, "A")).as("another's F").isTrue();
                    assertThat(copy.isClOrdIdTaken("X", 1, "B")).as("its own").isFalse();
                }

                if (refused) {
                    active.restoreAfterRefusal(1L, pending);
                    spare.clOrdIdReplica(1L, "X");
                } else {
                    b.clearPendingRequest();
                    active.requestEnded(1L, "Z", false);
                }
                spare.requestEndedReplica(1L, "Z", refused);
                for (final OrderContextStore copy : List.of(replayed(log), spare)) {
                    assertThat(copy.getOrderIdByClOrdId("X", 1, "B")).isEqualTo(refused ? 1L : -1L);
                    assertThat(copy.isClOrdIdTaken("X", 1, "A")).as("refused=%s", refused).isEqualTo(refused);
                }
            }
        }
    }

    @Test
    @DisplayName("a replay keeps a live order's ClOrdID, though an old log has another participant's cancel take it")
    void aReplayKeepsAClOrdIdAnOldCancelTook() {
        store.putDirect(order(1L, "X", "A"));
        store.putDirect(order(2L, "M", "B"));
        store.updateClOrdIdDirect(2L, "X"); // a cancel of M, with A's ClOrdID
        assertThat(store.getOrderIdByClOrdId("X", 1, "A")).isEqualTo(1L);
        store.removeDirect(2L);
        assertThat(store.getOrderIdByClOrdId("X", 1, "A")).isEqualTo(1L);
    }

    @Test
    @DisplayName("a lookup checks the owner of the order it returns, though a refusal gives the ClOrdID back meanwhile")
    void aLookupChecksTheOrderItReturns() throws ReflectiveOperationException {
        store.put(order(1L, "X", "A"));
        AtomicInteger reads = new AtomicInteger();
        // The first read is from before the refusal on the other thread, and the next from after it.
        Map<String, Long> index = new ConcurrentHashMap<>(Map.of("X", 1L)) {
            private static final long serialVersionUID = 1L;

            @Override
            public @Nullable Long get(final Object key) {
                return reads.getAndIncrement() == 0 ? null : super.get(key);
            }
        };
        Field field = OrderContextStore.class.getDeclaredField("clOrdIdIndex");
        field.setAccessible(true);
        field.set(store, index);

        assertThat(store.getOrderIdByClOrdId("X", 1, "B")).as("not A's order").isEqualTo(-1L);
        assertThat(store.getOrderIdByClOrdId("X", 1, "A")).as("the order is there to be found").isEqualTo(1L);
    }

    @Test
    @DisplayName("a removed order takes no ClOrdID with it that is another order's now, live, replayed or on a spare")
    void aRemovalTakesNoClOrdIdFromAnother() {
        for (final boolean direct : new boolean[] {false, true}) {
            OrderContextStore orders = new OrderContextStore();
            orders.put(order(2L, "Y", "B"));
            orders.put(order(3L, "Y", "A")); // once B's other order, which had Y last, has let it go
            if (direct) {
                orders.removeDirect(2L);
            } else {
                orders.remove(2L);
            }
            assertThat(orders.getOrderIdByClOrdId("Y", 1, "A")).as("direct=%s", direct).isEqualTo(3L);
        }
    }

    @Test
    @DisplayName("a renamed order takes no ClOrdID with it that is another order's now, live, replayed or on a spare")
    void aRenameTakesNoClOrdIdFromAnother() {
        for (final boolean direct : new boolean[] {false, true}) {
            OrderContextStore orders = new OrderContextStore();
            orders.put(order(2L, "Y", "B"));
            orders.put(order(3L, "Y", "A"));
            if (direct) {
                orders.updateClOrdIdDirect(2L, "W");
            } else {
                orders.updateClOrdId(2L, "W");
            }
            assertThat(orders.getOrderIdByClOrdId("Y", 1, "A")).as("direct=%s", direct).isEqualTo(3L);
            assertThat(orders.getOrderIdByClOrdId("W", 1, "B")).as("direct=%s", direct).isEqualTo(2L);
        }
    }

    /// A cancel of the order, accepted and not answered yet, as the translator makes it.
    private static MutableOrderContext.PendingRequest request(final OrderContextStore orders,
            final MutableOrderContext order, final String clOrdId) {
        order.beginRequest(false, clOrdId);
        MutableOrderContext.PendingRequest pending = Objects.requireNonNull(order.pendingRequest());
        orders.requestBegun(order);
        orders.updateClOrdId(order.orderId(), clOrdId);
        return pending;
    }

    private static OrderContextStore replayed(final OrderContextLogWriter log) {
        OrderContextStore restarted = new OrderContextStore();
        log.replayInto(restarted);
        return restarted;
    }

    private static MutableOrderContext order(final long orderId, final String clOrdId, final String compId) {
        return new MutableOrderContext(new OrderContext(orderId, clOrdId, 1, 1, 0, 0, 0,
                10_000L, 100L, 0L, 0L, 0, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0), "AAPL", null, compId);
    }
}
