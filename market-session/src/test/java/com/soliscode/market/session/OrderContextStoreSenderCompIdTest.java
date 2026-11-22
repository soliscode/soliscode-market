/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.Objects;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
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
    @DisplayName("find by comp id and cl ord id returns context when added")
    void findByCompIdAndClOrdIdReturnsContextWhenAdded() {
        MutableOrderContext ctx = newCtx(1L, "C-001", 11 /*sessionId*/, "CLIENT1");
        store.put(ctx);

        MutableOrderContext result = Objects.requireNonNull(
                store.findByCompIdAndClOrdId("CLIENT1", "C-001"));

        assertThat(result.orderId()).isEqualTo(1L);
        assertThat(result.senderCompID()).isEqualTo("CLIENT1");
    }

    @Test
    @DisplayName("find by comp id and cl ord id returns null when sender comp id mismatches")
    void findByCompIdAndClOrdIdReturnsNullWhenSenderCompIdMismatches() {
        store.put(newCtx(1L, "C-001", 11, "CLIENT1"));

        MutableOrderContext result = store.findByCompIdAndClOrdId("CLIENT2", "C-001");

        assertThat(result).isNull();
    }

    @Test
    @DisplayName("find by comp id and cl ord id returns null when cl ord id mismatches")
    void findByCompIdAndClOrdIdReturnsNullWhenClOrdIdMismatches() {
        store.put(newCtx(1L, "C-001", 11, "CLIENT1"));

        MutableOrderContext result = store.findByCompIdAndClOrdId("CLIENT1", "OTHER");

        assertThat(result).isNull();
    }

    @Test
    @DisplayName("find by comp id and cl ord id resolves after session id change")
    void findByCompIdAndClOrdIdResolvesAfterSessionIdChange() {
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
    @DisplayName("find by comp id and cl ord id distinguishes contexts by comp id")
    void findByCompIdAndClOrdIdDistinguishesContextsByCompId() {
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
    @DisplayName("find by order id returns context when added")
    void findByOrderIdReturnsContextWhenAdded() {
        store.put(newCtx(42L, "C-042", 11, "CLIENT1"));

        MutableOrderContext result = Objects.requireNonNull(store.findByOrderId(42L));

        assertThat(result.orderId()).isEqualTo(42L);
    }

    @Test
    @DisplayName("find by order id returns null when absent")
    void findByOrderIdReturnsNullWhenAbsent() {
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
