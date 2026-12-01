/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.OrderContext;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0148 / ADR-020 — recovered orders carry the pre-restart integer
/// sessionId; participant CompIDs are restart-stable. These tests pin the
/// participant-aware store matching and pending-gate decrement that the
/// outbound routing fallback and CoD rely on.
@Tag("unit")
class Adr020RecoveredOrderTest {

    @Test
    @DisplayName("count and enumerate match recovered orders by participant comp id without double counting")
    void countAndEnumerateMatchRecoveredOrdersByParticipantCompIdWithoutDoubleCounting() {
        OrderContextStore store = new OrderContextStore();
        // Recovered order: pre-restart sessionId=1, participant TRADER1.
        store.put(context(1L, "REC-1", 1, "TRADER1"));
        // Live order: post-restart sessionId=2, same participant.
        store.put(context(2L, "LIVE-2", 2, "TRADER1"));
        // Unrelated participant on the stale id.
        store.put(context(3L, "OTHER-3", 1, "TRADER9"));

        assertThat(store.countNonTerminal(2, "TRADER1"))
                .as("live + recovered, no double count")
                .isEqualTo(2);
        assertThat(store.countNonTerminal(1, "TRADER1"))
                .as("T-0182: not TRADER9's, though its saved number is TRADER1's now")
                .isEqualTo(2);
        assertThat(store.countNonTerminal(2, null))
                .as("T-0182: an order with a CompID is never matched by its number")
                .isZero();

        java.util.List<Long> seen = new java.util.ArrayList<>();
        store.enumerateOpenOrders(2, "TRADER1", ctx -> seen.add(ctx.orderId()));
        assertThat(seen).containsExactlyInAnyOrder(1L, 2L);
    }

    @Test
    @DisplayName("pending gate decrements by participant when encoded session id is stale")
    void pendingGateDecrementsByParticipantWhenEncodedSessionIdIsStale() {
        PendingCancelAllRegistry registry = new PendingCancelAllRegistry();
        // Registered under the LIVE post-restart sessionId.
        registry.register(2, "RCMARKET", "TRADER1", 2);

        // CANCELLED events for recovered orders carry the stale id (1) —
        // decrementBySessionId(1) would never find the entry.
        registry.decrementByParticipant("TRADER1");
        assertThat(registry.contains("RCMARKET", "TRADER1")).isTrue();
        registry.decrementByParticipant("TRADER1");
        assertThat(registry.contains("RCMARKET", "TRADER1"))
                .as("gate cleared after all recovered cancels confirmed")
                .isFalse();
    }

    private static MutableOrderContext context(final long orderId, final String clOrdId,
            final int sessionId, final String participantCompId) {
        OrderContext immutable = new OrderContext(
                orderId, clOrdId, 1, sessionId, 1, 2, 1, 100_0000L, 100L,
                0L, 0L, 1, 1, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        return new MutableOrderContext(immutable, "AAPL", "ACC", participantCompId);
    }
}
