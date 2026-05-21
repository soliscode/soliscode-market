package com.soliscode.market.session;

import org.assertj.core.data.Offset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderContext;

import quickfix.FieldNotFound;
import quickfix.Message;
import quickfix.SessionID;
import quickfix.field.LastPx;
import quickfix.field.MsgType;
import quickfix.field.NoSides;

import static org.assertj.core.api.Assertions.assertThat;

/// Phase A.2 — covers the cross-session drop-copy pairing fix.
///
/// The `TradePairingCoordinator` replaces the broken per-`SessionHandler`
/// pairing logic that only worked for self-trades within a single FIX session. These
/// tests drive the coordinator with synthetic `MatchingEvent`s belonging to
/// different sessions and verify that:
///
///
///   - A cross-session fill (CLIENT1 buys, CLIENT2 sells) produces a single
///       `TradeCaptureReport` fanned out to both firms.
///   - A self-trade within a single session continues to produce a TCR.
///   - Non-fill events (New, Cancelled, Replace, Rejected, Expired) are ignored
///       and never advance the pending-pair state.
///   - Fill events for orders with no firm id are skipped (they cannot be
///       associated with a drop-copy subscription).
///   - Aggressor field snapshotting protects against the matching-engine
///       flyweight reuse race: even if the source aggressor event is mutated
///       between the two legs, the TCR still carries the original aggressor
///       fields.
///   - `TradePairingCoordinator.reset()` clears the half-pair state.
///
///
/// The original Phase 8.1 production bug — pairing performed by per-handler
/// fields that only saw one leg of cross-session fills — is the regression that
/// tests 1 and 5 below specifically guard against.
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
        TradeCaptureReportBuilder builder =
                new TradeCaptureReportBuilder(new TradeReportIdGenerator(0L));
        coordinator = new TradePairingCoordinator(store, builder, dispatcher);

        // Register one drop-copy session for each firm so fan-out has a target.
        dispatcher.register(new SessionID("FIX.4.4", "DC1", "MARKET"), FIRM_A);
        dispatcher.register(new SessionID("FIX.4.4", "DC2", "MARKET"), FIRM_B);
    }

    /// ---------------------------------------------------------------------
    /// 1. Cross-session pairing — the regression case from Phase 8.1
    /// ---------------------------------------------------------------------

    @Test
    void should_pairCrossSessionFill_andFanOutToBothFirms() {
        seedOrder(orderId(SESSION_A, 100), FIRM_A, "AGG-1");
        seedOrder(orderId(SESSION_B, 200), FIRM_B, "PAS-1");

        coordinator.onEvent(fillEvent(orderId(SESSION_A, 100), 12_3450L, 50L, 0L));
        assertThat(coordinator.hasPendingPair())
                .as("first leg parks pending state")
                .isTrue();

        coordinator.onEvent(fillEvent(orderId(SESSION_B, 200), 12_3450L, 50L, 0L));
        assertThat(coordinator.hasPendingPair())
                .as("second leg clears pending state")
                .isFalse();

        // Both firms received exactly one TCR.
        Message tcrA = pollOnly(FIRM_A);
        Message tcrB = pollOnly(FIRM_B);
        assertThat(tcrA).isNotNull();
        assertThat(tcrB).isNotNull();

        // Both fan-outs receive the SAME message instance (single build call).
        assertThat(tcrA).isSameAs(tcrB);
        assertThat(msgType(tcrA)).isEqualTo("AE");
        assertThat(noSides(tcrA)).isEqualTo(2);
    }

    /// ---------------------------------------------------------------------
    /// 2. Self-trade still produces a TCR
    /// ---------------------------------------------------------------------

    @Test
    void should_pairSelfTrade_withinSingleFirm_andFanOutOnceWithDedup() {
        seedOrder(orderId(SESSION_A, 100), FIRM_A, "AGG-1");
        seedOrder(orderId(SESSION_A, 101), FIRM_A, "PAS-1");

        coordinator.onEvent(fillEvent(orderId(SESSION_A, 100), 10_0000L, 50L, 0L));
        coordinator.onEvent(fillEvent(orderId(SESSION_A, 101), 10_0000L, 50L, 0L));

        Message tcr = pollOnly(FIRM_A);
        assertThat(tcr).isNotNull();
        // Firm B was not involved → its DC session sees nothing.
        assertThat(dispatcher.allSessions().stream()
                .filter(s -> s.firmId() == FIRM_B)
                .findFirst().orElseThrow().queue().poll()).isNull();
    }

    /// ---------------------------------------------------------------------
    /// 3. Non-fill events are skipped
    /// ---------------------------------------------------------------------

    @Test
    void should_skipNonFillEvents_andLeavePendingStateUnchanged() {
        seedOrder(orderId(SESSION_A, 100), FIRM_A, "AGG-1");

        // execType=0 (New), 3 (Cancelled), 4 (Rejected), 5 (Replace), 6 (Expired) — none of these
        // should park or clear the pending pair state.
        for (int execType : new int[] {0, 3, 4, 5, 6}) {
            coordinator.onEvent(typedEvent(orderId(SESSION_A, 100), execType));
            assertThat(coordinator.hasPendingPair())
                    .as("execType=" + execType + " must not advance pairing")
                    .isFalse();
        }
    }

    /// ---------------------------------------------------------------------
    /// 4. Fills with no firmId are ignored
    /// ---------------------------------------------------------------------

    @Test
    void should_ignoreFill_whenOrderContextHasNoFirmId() {
        long orderId = orderId(SESSION_A, 100);
        store.put(new MutableOrderContext(
                new OrderContext(orderId, "ANON", INSTRUMENT, SESSION_A,
                        0, 0, 0, 0L, 100L, 0L, 0L, 0,
                        /* firmId = */ 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0),
                "AAPL", "ACC1"));

        coordinator.onEvent(fillEvent(orderId, 10_0000L, 50L, 0L));

        assertThat(coordinator.hasPendingPair()).isFalse();
        assertThat(dispatcher.allSessions().get(0).queue().poll()).isNull();
    }

    /// ---------------------------------------------------------------------
    /// 5. Flyweight safety — aggressor snapshot survives source mutation
    /// ---------------------------------------------------------------------

    @Test
    void should_useSnapshottedAggressorFields_whenSourceEventMutatedBetweenLegs() {
        seedOrder(orderId(SESSION_A, 100), FIRM_A, "AGG-1");
        seedOrder(orderId(SESSION_B, 200), FIRM_B, "PAS-1");

        /// Simulate the matching-engine flyweight reuse: pass a single mutable
        /// event for the aggressor leg, then MUTATE it before the passive leg
        /// arrives. The coordinator must have snapshotted the original values.
        FlyweightEvent flyweight = new FlyweightEvent();
        flyweight.bind(orderId(SESSION_A, 100), /* execType */ 2,
                /* fillPx */ 12_3450L, /* fillQty */ 50L, /* leaves */ 0L,
                /* cumQty */ 50L);
        coordinator.onEvent(flyweight);

        // Mutate the flyweight to a totally different fill (different price /
        // quantity) before the passive leg arrives.
        flyweight.bind(orderId(SESSION_A, 999), /* execType */ 2,
                /* fillPx */ 99_9999L, /* fillQty */ 9999L, /* leaves */ 5L,
                /* cumQty */ 9999L);

        // Passive leg arrives.
        coordinator.onEvent(fillEvent(orderId(SESSION_B, 200), 12_3450L, 50L, 0L));

        Message tcr = pollOnly(FIRM_A);
        assertThat(tcr).isNotNull();

        // The TCR's LastPx should reflect the ORIGINAL aggressor price, not the
        // mutated value. (12.345, not 9.99999)
        try {
            double lastPx = tcr.getDouble(LastPx.FIELD);
            assertThat(lastPx).isCloseTo(12.345, Offset.offset(1e-6));
        } catch (FieldNotFound e) {
            throw new AssertionError("LastPx not present in TCR", e);
        }
    }

    /// ---------------------------------------------------------------------
    /// 6. Reset clears half-pair state
    /// ---------------------------------------------------------------------

    @Test
    void should_clearPendingState_onReset() {
        seedOrder(orderId(SESSION_A, 100), FIRM_A, "AGG-1");
        coordinator.onEvent(fillEvent(orderId(SESSION_A, 100), 10_0000L, 50L, 0L));
        assertThat(coordinator.hasPendingPair()).isTrue();

        coordinator.reset();
        assertThat(coordinator.hasPendingPair()).isFalse();
    }

    /// ---------------------------------------------------------------------
    /// 7. Disabled coordinator is a safe no-op
    /// ---------------------------------------------------------------------

    @Test
    void should_beNoOp_whenBuilderOrDispatcherIsNull() {
        TradePairingCoordinator disabled =
                new TradePairingCoordinator(store, null, null);
        seedOrder(orderId(SESSION_A, 100), FIRM_A, "AGG-1");

        assertThat(disabled.isEnabled()).isFalse();
        disabled.onEvent(fillEvent(orderId(SESSION_A, 100), 10_0000L, 50L, 0L));
        assertThat(disabled.hasPendingPair()).isFalse();
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    /// Pack the (sessionId, counter) tuple the same way SessionHandler does.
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

    /// Returns the single message enqueued for the given firm; asserts none more remain.
    private Message pollOnly(final int firmId) {
        DropCopySessionState state = dispatcher.allSessions().stream()
                .filter(s -> s.firmId() == firmId)
                .findFirst()
                .orElseThrow(() -> new AssertionError("No DC session for firm " + firmId));
        Message first = state.queue().poll();
        assertThat(state.queue().poll())
                .as("Expected exactly one TCR for firm " + firmId)
                .isNull();
        return first;
    }

    private static String msgType(final Message m) {
        try {
            return m.getHeader().getString(MsgType.FIELD);
        } catch (FieldNotFound e) {
            throw new AssertionError("MsgType missing", e);
        }
    }

    private static int noSides(final Message m) {
        try {
            return m.getInt(NoSides.FIELD);
        } catch (FieldNotFound e) {
            throw new AssertionError("NoSides missing", e);
        }
    }

    /// Mutable `MatchingEvent` simulating the matching-engine flyweight
    /// reuse pattern. The same instance is rebound between calls.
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
