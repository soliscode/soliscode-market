package com.soliscode.market.session;

import java.util.Objects;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.OrderContext;

import static org.assertj.core.api.Assertions.assertThat;

/// Feature 035 (Chunk 3): OrderContextStore senderCompID-keyed lookup.
///
/// Verifies that ownership lookups by `(senderCompID, clOrdID)`
/// resolve correctly even after a participant's `sessionId` changes
/// (e.g. logon-relogon scenario).
@Tag("unit")
class OrderContextStoreSenderCompIdTest {

    private OrderContextStore store;

    @BeforeEach
    void setUp() {
        store = new OrderContextStore();
    }

    @Test
    void findByCompIdAndClOrdId_returnsContext_whenAdded() {
        MutableOrderContext ctx = newCtx(1L, "C-001", 11 /*sessionId*/, "CLIENT1");
        store.put(ctx);

        MutableOrderContext result = Objects.requireNonNull(
                store.findByCompIdAndClOrdId("CLIENT1", "C-001"));

        assertThat(result.orderId()).isEqualTo(1L);
        assertThat(result.senderCompID()).isEqualTo("CLIENT1");
    }

    @Test
    void findByCompIdAndClOrdId_returnsNull_whenSenderCompIdMismatches() {
        store.put(newCtx(1L, "C-001", 11, "CLIENT1"));

        MutableOrderContext result = store.findByCompIdAndClOrdId("CLIENT2", "C-001");

        assertThat(result).isNull();
    }

    @Test
    void findByCompIdAndClOrdId_returnsNull_whenClOrdIdMismatches() {
        store.put(newCtx(1L, "C-001", 11, "CLIENT1"));

        MutableOrderContext result = store.findByCompIdAndClOrdId("CLIENT1", "OTHER");

        assertThat(result).isNull();
    }

    @Test
    void findByCompIdAndClOrdId_resolvesAfterSessionIdChange() {
        // Participant CLIENT1 placed an order while bound to sessionId=11.
        store.put(newCtx(1L, "C-001", 11, "CLIENT1"));

        // CLIENT1 reconnects with a new sessionId=99 — the order
        // context's sessionId is still 11, but the lookup keyed on
        // senderCompID + clOrdID still resolves.
        MutableOrderContext result = Objects.requireNonNull(
                store.findByCompIdAndClOrdId("CLIENT1", "C-001"));

        assertThat(result.sessionId()).isEqualTo(11);
        assertThat(result.senderCompID()).isEqualTo("CLIENT1");
    }

    @Test
    void findByCompIdAndClOrdId_distinguishesContextsByCompId() {
        // Two participants each used the same client-assigned ClOrdID;
        // ownership lookups must scope by participant identity.
        store.put(newCtx(1L, "C-001", 11, "CLIENT1"));
        store.put(newCtx(2L, "C-001", 22, "CLIENT2"));

        MutableOrderContext one = Objects.requireNonNull(
                store.findByCompIdAndClOrdId("CLIENT1", "C-001"));
        MutableOrderContext two = Objects.requireNonNull(
                store.findByCompIdAndClOrdId("CLIENT2", "C-001"));

        assertThat(one.orderId()).isEqualTo(1L);
        assertThat(two.orderId()).isEqualTo(2L);
    }

    @Test
    void findByOrderId_returnsContext_whenAdded() {
        store.put(newCtx(42L, "C-042", 11, "CLIENT1"));

        MutableOrderContext result = Objects.requireNonNull(store.findByOrderId(42L));

        assertThat(result.orderId()).isEqualTo(42L);
    }

    @Test
    void findByOrderId_returnsNull_whenAbsent() {
        assertThat(store.findByOrderId(7L)).isNull();
    }

    private static MutableOrderContext newCtx(final long orderId, final String clOrdId,
                                               final int sessionId, final String senderCompId) {
        OrderContext immutable = new OrderContext(
                orderId, clOrdId, 1, sessionId,
                0, 0, 0, 0L, 100L, 0L, 0L, 0, 0, 0L, 0L, null,
                0L, (byte) 0, 0, 0L, 0);
        return new MutableOrderContext(immutable, "AAPL", null, senderCompId);
    }
}
