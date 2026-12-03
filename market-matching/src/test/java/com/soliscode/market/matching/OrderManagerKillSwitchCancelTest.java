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
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for `OrderManager`'s kill-switch cancel cascade
/// (`cancelAllForSession/Firm/Account`).
///
/// Verifies the right orders are cancelled, indexes are emptied, and
/// the `OrderStatePool` releases entries cleanly so the `liveOrderCount`
/// returns to zero. Phase 2.2 of the system test coverage plan.
@Tag("unit")
class OrderManagerKillSwitchCancelTest {

    private OrderStatePool statePool;
    private OrderManager orderManager;
    private ClobMatchingEngine engine;
    private List<MatchingEvent> capturedEvents;

    @BeforeEach
    void setUp() {
        statePool = new OrderStatePool(64);
        StopEntryPool stopEntryPool = new StopEntryPool(16);
        ArrayDequePool<StopEntry> stopDequePool = new ArrayDequePool<>(16, 4);
        StopList stopList = new StopList(8, 16, stopEntryPool, stopDequePool, 4);
        orderManager = new OrderManager(64, statePool, stopList);
        engine = EngineFixtures.defaultEngine();
        capturedEvents = new ArrayList<>();
    }

    @Test
    @DisplayName("should cancel all for session and empty indexes")
    void shouldCancelAllForSessionAndEmptyIndexes() {
        // Three orders on session 1 plus one on session 2.
        submitLimit(orderId(1, 1), 1, 100_0000L, 10, 1, 100);
        submitLimit(orderId(1, 2), 1, 99_0000L,  20, 1, 100);
        submitLimit(orderId(1, 3), 1, 98_0000L,  30, 1, 100);
        submitLimit(orderId(2, 1), 2, 97_0000L,  40, 2, 200);
        assertThat(orderManager.liveOrderCount()).isEqualTo(4);

        orderManager.cancelAllForSession(1, capturedEvents::add, engine);

        // All three session-1 orders cancelled, session-2 untouched.
        assertThat(orderManager.liveOrderCount()).isEqualTo(1);
        assertThat(orderManager.getState(orderId(2, 1))).isNotNull();
        assertThat(orderManager.getState(orderId(1, 1))).isNull();
        assertThat(orderManager.getState(orderId(1, 2))).isNull();
        assertThat(orderManager.getState(orderId(1, 3))).isNull();

        long cancelledForSession1 = capturedEvents.stream()
                .filter(e -> e.execType() == ExecType.CANCELLED.wireValue())
                .count();
        assertThat(cancelledForSession1).isEqualTo(3);

        // Cancelling again is a no-op.
        capturedEvents.clear();
        orderManager.cancelAllForSession(1, capturedEvents::add, engine);
        assertThat(capturedEvents).isEmpty();
    }

    @Test
    @DisplayName("a CANCEL_ALL command reports each cancelled order once, by its own order id (T-0539)")
    void cancelAllCommandReportsEachOrderOnce() {
        submitLimit(orderId(1, 1), 1, 100_0000L, 10, 1, 100);
        submitLimit(orderId(1, 2), 1, 99_0000L,  20, 1, 100);
        submitLimit(orderId(1, 3), 1, 98_0000L,  30, 1, 100);

        List<MatchingEvent> events = orderManager.process(
                new MutableMatchingCommand().commandType(4).sessionId(1).instrumentId(1), engine);

        assertThat(events.stream().filter(e -> e.execType() == ExecType.CANCELLED.wireValue())
                .map(MatchingEvent::orderId))
                .containsExactlyInAnyOrder(orderId(1, 1), orderId(1, 2), orderId(1, 3));
    }

    @Test
    @DisplayName("a CANCEL_ALL command for every session reports each cancelled order once (T-0539)")
    void cancelAllCommandForEverySessionReportsEachOrderOnce() {
        submitLimit(orderId(1, 1), 1, 100_0000L, 10, 1, 100);
        submitLimit(orderId(2, 1), 2, 99_0000L,  20, 2, 200);

        List<MatchingEvent> events = orderManager.process(new MutableMatchingCommand().commandType(4)
                .sessionId(OrderManager.ALL_SESSIONS_SENTINEL).instrumentId(1), engine);

        assertThat(events.stream().filter(e -> e.execType() == ExecType.CANCELLED.wireValue())
                .map(MatchingEvent::orderId))
                .containsExactlyInAnyOrder(orderId(1, 1), orderId(2, 1));
    }

    @Test
    @DisplayName("should cancel all for firm across sessions")
    void shouldCancelAllForFirmAcrossSessions() {
        // Firm 100: orders on session 1 AND session 2. Firm 200: orders on session 3.
        submitLimit(orderId(1, 1), 1, 100_0000L, 10, 1, 100);
        submitLimit(orderId(2, 1), 2, 99_0000L, 10, 1, 100);
        submitLimit(orderId(2, 2), 2, 98_0000L, 10, 2, 100);
        submitLimit(orderId(3, 1), 3, 97_0000L, 10, 3, 200);
        assertThat(orderManager.liveOrderCount()).isEqualTo(4);

        orderManager.cancelAllForFirm(100, capturedEvents::add, engine);

        assertThat(orderManager.liveOrderCount()).isEqualTo(1);
        assertThat(orderManager.getState(orderId(3, 1))).isNotNull();
        long cancelled = capturedEvents.stream()
                .filter(e -> e.execType() == ExecType.CANCELLED.wireValue())
                .count();
        assertThat(cancelled).isEqualTo(3);
    }

    @Test
    @DisplayName("should cancel all for account across sessions and firms")
    void shouldCancelAllForAccountAcrossSessionsAndFirms() {
        // Account 7: split across sessions 1 and 2 (different firms).
        // Account 8: only on session 3.
        submitLimit(orderId(1, 1), 1, 100_0000L, 10, 1, 100);
        submitLimit(orderId(2, 1), 2, 99_0000L,  10, 1, 100);
        submitLimit(orderId(2, 2), 2, 98_0000L,  10, 2, 100);
        submitLimit(orderId(3, 1), 3, 97_0000L,  10, 3, 200);
        // Use account 7 for first two, account 8 for the rest.
        // We need to set the account explicitly via fixture variant.
        statePool = new OrderStatePool(64);
        orderManager = new OrderManager(64, statePool,
                new StopList(8, 16, new StopEntryPool(16),
                        new ArrayDequePool<>(16, 4), 4));
        engine = EngineFixtures.defaultEngine();
        capturedEvents.clear();

        submitLimit(orderId(1, 1), 1, 100_0000L, 10, 7, 100);
        submitLimit(orderId(2, 1), 2,  99_0000L, 10, 7, 100);
        submitLimit(orderId(3, 1), 3,  97_0000L, 10, 8, 200);
        assertThat(orderManager.liveOrderCount()).isEqualTo(3);

        orderManager.cancelAllForAccount(7, capturedEvents::add, engine);

        assertThat(orderManager.liveOrderCount()).isEqualTo(1);
        assertThat(orderManager.getState(orderId(3, 1))).isNotNull();
        long cancelled = capturedEvents.stream()
                .filter(e -> e.execType() == ExecType.CANCELLED.wireValue())
                .count();
        assertThat(cancelled).isEqualTo(2);
    }

    @Test
    @DisplayName("should release pool entries when cancel all for session")
    void shouldReleasePoolEntriesWhenCancelAllForSession() {
        // Fill the pool to verify entries are released after cancelAll.
        for (int i = 1; i <= 10; i++) {
            submitLimit(orderId(1, i), 1, (100_0000L - i * 1_0000L), 5, 1, 100);
        }
        assertThat(orderManager.liveOrderCount()).isEqualTo(10);

        orderManager.cancelAllForSession(1, capturedEvents::add, engine);

        assertThat(orderManager.liveOrderCount()).isZero();

        // Should be able to submit 10 fresh orders without exhausting the pool
        // (released entries returned to the pool).
        for (int i = 1; i <= 10; i++) {
            submitLimit(orderId(1, 100 + i), 1, (90_0000L - i * 1_0000L), 5, 1, 100);
        }
        assertThat(orderManager.liveOrderCount()).isEqualTo(10);
    }

    @Test
    @DisplayName("should handle empty index when cancel all for unknown session")
    void shouldHandleEmptyIndexWhenCancelAllForUnknownSession() {
        submitLimit(orderId(1, 1), 1, 100_0000L, 10, 1, 100);
        orderManager.cancelAllForSession(99, capturedEvents::add, engine);
        assertThat(capturedEvents).isEmpty();
        assertThat(orderManager.liveOrderCount()).isEqualTo(1);
    }

    /// -------------------------------------------------------------------------
    /// Helpers
    /// -------------------------------------------------------------------------

    private void submitLimit(final long orderId, final int sessionId, final long price, final long qty,
                             final int accountId, final int firmId) {
        MutableMatchingCommand cmd = new MutableMatchingCommand()
                .commandType(1)
                .sessionId(sessionId)
                .instrumentId(1)
                .orderId(orderId)
                .side(0)
                .orderType(0)
                .price(price)
                .quantity(qty)
                .accountId(accountId)
                .firmId(firmId)
                .clOrdId("BUY-" + orderId);
        orderManager.process(cmd, engine);
    }

    /// Encodes sessionId in upper 16 bits, sequence in low 48.
    private static long orderId(final int sessionId, final int seq) {
        return ((long) sessionId << 48) | seq;
    }
}
