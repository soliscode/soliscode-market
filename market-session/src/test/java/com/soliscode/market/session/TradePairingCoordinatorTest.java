/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderContext;

import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;

/// Covers the cross-session drop-copy pairing logic with the
/// T-0129 slice 4c2g Artio-side data model.
///
/// `TradePairingCoordinator` now hands off immutable
/// [DropCopyTradeRecord] instances to the dispatcher; assertions
/// inspect the queued records directly. The earlier QFJ
/// `QuickFIX/J Message` round-trip has been removed.
@Tag("unit")
class TradePairingCoordinatorTest {

    private static final int FIRM_A = 1;
    private static final int FIRM_B = 2;
    private static final int SESSION_A = 1;
    private static final int SESSION_B = 2;
    private static final int INSTRUMENT = 1;

    private OrderContextStore store;
    private DropCopyDispatcher dispatcher;
    private TradePairingCoordinator coordinator;

    @BeforeEach
    void setUp() {
        store = new OrderContextStore();
        dispatcher = new DropCopyDispatcher(64);
        coordinator = new TradePairingCoordinator(store, dispatcher);

        // Register one drop-copy session for each firm so fan-out has a target.
        dispatcher.register("FIX.4.4:MARKET->DC-A", Mockito.mock(Session.class), FIRM_A);
        dispatcher.register("FIX.4.4:MARKET->DC-B", Mockito.mock(Session.class), FIRM_B);
    }

    @Test
    @DisplayName("should pair cross session fill and fan out to both firms")
    void shouldPairCrossSessionFillAndFanOutToBothFirms() {
        seedOrder(orderId(SESSION_A, 100), FIRM_A, "AGG-1");
        seedOrder(orderId(SESSION_B, 200), FIRM_B, "PAS-1");

        coordinator.onEvent(fillEvent(orderId(SESSION_A, 100), 12_3450L, 50L, 0L));
        assertThat(coordinator.hasPendingPair()).isTrue();

        coordinator.onEvent(fillEvent(orderId(SESSION_B, 200), 12_3450L, 50L, 0L));
        assertThat(coordinator.hasPendingPair()).isFalse();

        DropCopyTradeRecord tcrA = pollOnly(FIRM_A);
        DropCopyTradeRecord tcrB = pollOnly(FIRM_B);
        assertThat(tcrA).isNotNull();
        assertThat(tcrB).isNotNull();
        assertThat(tcrA).isSameAs(tcrB);
        assertThat(tcrA.aggressorFirmId()).isEqualTo(FIRM_A);
        assertThat(tcrA.passiveFirmId()).isEqualTo(FIRM_B);
        assertThat(tcrA.lastPrice()).isEqualTo(12_3450L);
        assertThat(tcrA.lastQuantity()).isEqualTo(50L);
    }

    @Test
    @DisplayName("should pair self trade within single session and fan out once")
    void shouldPairSelfTradeWithinSingleSessionAndFanOutOnce() {
        seedOrder(orderId(SESSION_A, 100), FIRM_A, "AGG-1");
        seedOrder(orderId(SESSION_A, 101), FIRM_A, "PAS-1");

        coordinator.onEvent(fillEvent(orderId(SESSION_A, 100), 10_0000L, 50L, 0L));
        coordinator.onEvent(fillEvent(orderId(SESSION_A, 101), 10_0000L, 50L, 0L));

        DropCopyTradeRecord tcr = pollOnly(FIRM_A);
        assertThat(tcr).isNotNull();
        assertThat(tcr.aggressorFirmId()).isEqualTo(FIRM_A);
        assertThat(tcr.passiveFirmId()).isEqualTo(FIRM_A);
    }

    @Test
    @DisplayName("should ignore non fill events")
    void shouldIgnoreNonFillEvents() {
        seedOrder(orderId(SESSION_A, 100), FIRM_A, "AGG-1");
        for (final int execType : new int[]{0, 3, 4, 5, 6, 7, 8}) {
            coordinator.onEvent(typedEvent(orderId(SESSION_A, 100), execType));
            assertThat(coordinator.hasPendingPair())
                    .as("execType=" + execType + " must not start pairing")
                    .isFalse();
        }
    }

    @Test
    @DisplayName("should skip fill events when order has no firm")
    void shouldSkipFillEventsWhenOrderHasNoFirm() {
        long orderId = orderId(SESSION_A, 100);
        OrderContext immutable = new OrderContext(
                orderId, "CL", INSTRUMENT, SESSION_A,
                0, 0, 0, 10_000L, 100L, 0L, 0L,
                /* accountId */ 0, /* firmId */ 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        store.put(new MutableOrderContext(immutable, "AAPL", "ACC1"));
        coordinator.onEvent(fillEvent(orderId, 10_0000L, 50L, 0L));
        assertThat(coordinator.hasPendingPair()).isFalse();
    }

    @Test
    @DisplayName("should use snapshotted aggressor fields when source event mutated between legs")
    void shouldUseSnapshottedAggressorFieldsWhenSourceEventMutatedBetweenLegs() {
        seedOrder(orderId(SESSION_A, 100), FIRM_A, "AGG-1");
        seedOrder(orderId(SESSION_B, 200), FIRM_B, "PAS-1");

        FlyweightEvent flyweight = new FlyweightEvent();
        flyweight.bind(orderId(SESSION_A, 100), /* execType */ 2,
                /* fillPx */ 12_3450L, /* fillQty */ 50L, /* leaves */ 0L,
                /* cumQty */ 50L);
        coordinator.onEvent(flyweight);

        // Mutate the flyweight before the passive leg arrives.
        flyweight.bind(orderId(SESSION_A, 999), /* execType */ 2,
                /* fillPx */ 99_9999L, /* fillQty */ 9999L, /* leaves */ 5L,
                /* cumQty */ 9999L);

        coordinator.onEvent(fillEvent(orderId(SESSION_B, 200), 12_3450L, 50L, 0L));

        DropCopyTradeRecord tcr = pollOnly(FIRM_A);
        assertThat(tcr).isNotNull();
        // The aggressor leg's fillPrice must be the snapshotted 12_3450L,
        // not the post-mutation 99_9999L.
        assertThat(tcr.lastPrice()).isEqualTo(12_3450L);
        assertThat(tcr.lastQuantity()).isEqualTo(50L);
    }

    @Test
    @DisplayName("should clear pending state on reset")
    void shouldClearPendingStateOnReset() {
        seedOrder(orderId(SESSION_A, 100), FIRM_A, "AGG-1");
        coordinator.onEvent(fillEvent(orderId(SESSION_A, 100), 10_0000L, 50L, 0L));
        assertThat(coordinator.hasPendingPair()).isTrue();

        coordinator.reset();
        assertThat(coordinator.hasPendingPair()).isFalse();
    }

    @Test
    @DisplayName("should be no op when dispatcher is null")
    void shouldBeNoOpWhenDispatcherIsNull() {
        TradePairingCoordinator disabled = new TradePairingCoordinator(store, null);
        seedOrder(orderId(SESSION_A, 100), FIRM_A, "AGG-1");
        assertThat(disabled.isEnabled()).isFalse();
        disabled.onEvent(fillEvent(orderId(SESSION_A, 100), 10_0000L, 50L, 0L));
        assertThat(disabled.hasPendingPair()).isFalse();
    }

    @Test
    @DisplayName("a side with a cancel pending carries its order's last accepted ClOrdID (T-0387)")
    void sideWithACancelPendingCarriesTheLastAcceptedClOrdId() {
        seedOrder(orderId(SESSION_A, 100), FIRM_A, "AGG-1");
        seedOrder(orderId(SESSION_B, 200), FIRM_B, "PAS-1");
        pendRequest(orderId(SESSION_A, 100), false, "AGG-CXL");
        pendRequest(orderId(SESSION_B, 200), false, "PAS-CXL");

        coordinator.onEvent(fillEvent(orderId(SESSION_A, 100), 10_0000L, 50L, 50L));
        coordinator.onEvent(fillEvent(orderId(SESSION_B, 200), 10_0000L, 50L, 50L));

        DropCopyTradeRecord tcr = pollOnly(FIRM_A);
        assertThat(tcr.aggressorSide().clOrdId()).isEqualTo("AGG-1");
        assertThat(tcr.passiveSide().clOrdId()).isEqualTo("PAS-1");
    }

    @Test
    @DisplayName("the aggressor side of a replace's own fill carries the replace's ClOrdID (T-0387)")
    void aggressorSideOfAReplacesOwnFillCarriesTheReplacesClOrdId() {
        seedOrder(orderId(SESSION_A, 100), FIRM_A, "AGG-1");
        seedOrder(orderId(SESSION_B, 200), FIRM_B, "PAS-1");
        pendRequest(orderId(SESSION_A, 100), true, "AGG-RPL");

        coordinator.onEvent(fillEvent(orderId(SESSION_A, 100), 10_0000L, 50L, 0L, true));
        coordinator.onEvent(fillEvent(orderId(SESSION_B, 200), 10_0000L, 50L, 50L));

        DropCopyTradeRecord tcr = pollOnly(FIRM_A);
        assertThat(tcr.aggressorSide().clOrdId()).isEqualTo("AGG-RPL");
        assertThat(tcr.passiveSide().clOrdId()).isEqualTo("PAS-1");
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    /// Accepts a cancel (or cancel/replace) for the order and renames it, as the translator does.
    private void pendRequest(final long orderId, final boolean cancelReplace, final String requestClOrdId) {
        MutableOrderContext ctx = java.util.Objects.requireNonNull(store.get(orderId));
        ctx.beginRequest(cancelReplace, requestClOrdId);
        ctx.updateClOrdId(requestClOrdId);
    }

    private static long orderId(final int sessionId, final int counter) {
        return ((long) sessionId << 48) | (counter & 0x0000_FFFF_FFFF_FFFFL);
    }

    private void seedOrder(final long orderId, final int firmId, final String clOrdId) {
        OrderContext immutable = new OrderContext(
                orderId, clOrdId, INSTRUMENT,
                /* sessionId */ (int) (orderId >>> 48),
                /* side */ 0, 0, 0,
                10_000L, 100L, 0L, 0L,
                /* accountId */ 0, firmId, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        store.put(new MutableOrderContext(immutable, "AAPL", "ACC1"));
    }

    private static MatchingEvent fillEvent(final long orderId, final long fillPx,
                                           final long fillQty, final long leavesQty) {
        return fillEvent(orderId, fillPx, fillQty, leavesQty, false);
    }

    /// A fill, marked (T-0387) or not as made by the cancel/replace being applied.
    private static MatchingEvent fillEvent(final long orderId, final long fillPx,
                                           final long fillQty, final long leavesQty, final boolean replaceFill) {
        return new MatchingEvent() {
            @Override public int  eventType()           { return 1; }
            @Override public long orderId()             { return orderId; }
            @Override public int  execType()            { return leavesQty == 0 ? 2 : 1; }
            @Override public long fillPrice()           { return fillPx; }
            @Override public long fillQuantity()        { return fillQty; }
            @Override public long leavesQuantity()      { return leavesQty; }
            @Override public long cumulativeQuantity()  { return fillQty; }
            @Override public long eventSeqNo()          { return 0L; }
            @Override public long receiptTimestampNs()  { return 0L; }
            @Override public long executionTimestampNs() { return 0L; }
            @Override public String clOrdId()           { return ""; }
            @Override public boolean isReplaceFill()    { return replaceFill; }
        };
    }

    private static MatchingEvent typedEvent(final long orderId, final int execType) {
        return new MatchingEvent() {
            @Override public int  eventType()           { return 1; }
            @Override public long orderId()             { return orderId; }
            @Override public int  execType()            { return execType; }
            @Override public long fillPrice()           { return 0L; }
            @Override public long fillQuantity()        { return 0L; }
            @Override public long leavesQuantity()      { return 100L; }
            @Override public long cumulativeQuantity()  { return 0L; }
            @Override public long eventSeqNo()          { return 0L; }
            @Override public long receiptTimestampNs()  { return 0L; }
            @Override public long executionTimestampNs() { return 0L; }
            @Override public String clOrdId()           { return ""; }
        };
    }

    private DropCopyTradeRecord pollOnly(final int firmId) {
        DropCopySessionState state = dispatcher.allSessions().stream()
                .filter(s -> s.firmId() == firmId)
                .findFirst()
                .orElseThrow(() -> new AssertionError("No DC session for firm " + firmId));
        DropCopyTradeRecord first = state.queue().poll();
        assertThat(state.queue().poll())
                .as("Expected exactly one record for firm " + firmId)
                .isNull();
        return first;
    }

    private static final class FlyweightEvent implements MatchingEvent {
        private long orderId;
        private int  execType;
        private long fillPrice;
        private long fillQuantity;
        private long leavesQuantity;
        private long cumulativeQuantity;

        void bind(final long orderIdArg, final int execTypeArg, final long fillPriceArg,
                  final long fillQuantityArg, final long leavesQuantityArg, final long cumulativeQuantityArg) {
            this.orderId            = orderIdArg;
            this.execType           = execTypeArg;
            this.fillPrice          = fillPriceArg;
            this.fillQuantity       = fillQuantityArg;
            this.leavesQuantity     = leavesQuantityArg;
            this.cumulativeQuantity = cumulativeQuantityArg;
        }

        @Override public int  eventType()           { return 1; }
        @Override public long orderId()             { return orderId; }
        @Override public int  execType()            { return execType; }
        @Override public long fillPrice()           { return fillPrice; }
        @Override public long fillQuantity()        { return fillQuantity; }
        @Override public long leavesQuantity()      { return leavesQuantity; }
        @Override public long cumulativeQuantity()  { return cumulativeQuantity; }
        @Override public long eventSeqNo()          { return 0L; }
        @Override public long receiptTimestampNs()  { return 0L; }
        @Override public long executionTimestampNs() { return 0L; }
        @Override public String clOrdId()           { return ""; }
    }
}
