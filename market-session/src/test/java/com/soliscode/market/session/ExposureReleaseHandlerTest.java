package com.soliscode.market.session;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderContext;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class ExposureReleaseHandlerTest {

    private OpenOrderTracker openOrderTracker;
    private FirmOpenOrderTracker firmOpenOrderTracker;
    private OrderContextStore orderContextStore;
    private ExposureReleaseHandler handler;

    @BeforeEach
    void setUp() {
        openOrderTracker = new OpenOrderTracker(100, Long.MAX_VALUE);
        firmOpenOrderTracker = new FirmOpenOrderTracker(null);
        orderContextStore = new OrderContextStore();
        handler = new ExposureReleaseHandler(openOrderTracker, firmOpenOrderTracker);

        // Pre-add order 1 so removal is observable
        openOrderTracker.tryAddOrder(1L, 100_0000L);
    }

    @Test
    void onEvent_noOp_whenNonTerminalExecType() {
        // execType=0 (New) — not terminal
        handler.onEvent(event(1L, 0, 100L));
        assertThat(openOrderTracker.getRestingCount()).isEqualTo(1);
    }

    @Test
    void onEvent_noOp_whenPartialFill_withLeavesQtyGreaterThanZero() {
        // execType=1 (PartialFill), leavesQty>0 — not terminal
        handler.onEvent(event(1L, 1, 50L));
        assertThat(openOrderTracker.getRestingCount()).isEqualTo(1);
    }

    @Test
    void onEvent_removesOrder_whenFullFill() {
        // execType=2 (Fill), leavesQty=0 — terminal
        handler.onEvent(event(1L, 2, 0L));
        assertThat(openOrderTracker.getRestingCount()).isEqualTo(0);
    }

    @Test
    void onEvent_removesOrder_whenCancelled() {
        // execType=3 (Cancelled) — terminal
        handler.onEvent(event(1L, 3, 50L));
        assertThat(openOrderTracker.getRestingCount()).isEqualTo(0);
    }

    @Test
    void onEvent_removesOrder_whenRejected() {
        // execType=4 (Rejected) — terminal
        handler.onEvent(event(1L, 4, 0L));
        assertThat(openOrderTracker.getRestingCount()).isEqualTo(0);
    }

    @Test
    void onEvent_keepsTheOrder_whenACancelOrReplaceIsRefused() {
        // T-0219: execType=4 with a refused command type is a refusal of the request, not
        // the end of the order, which is still resting.
        for (int refused : new int[] {2, 3}) {
            handler.onEvent(new Refusal(1L, refused));
            assertThat(openOrderTracker.getRestingCount()).isEqualTo(1);
            assertThat(openOrderTracker.notionalOf(1L)).isEqualTo(100_0000L);
        }
    }

    @Test
    void undoRequest_putsTheOrdersExposureBack_afterARefusedReplace() {
        MutableOrderContext order = new MutableOrderContext(new OrderContext(
                1L, "ORD-1", 1, 1, 0, 0, 0, 10_000L, 100L, 0L, 0L, 1, 7, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0),
                "AAPL", "ACCT1");
        firmOpenOrderTracker.tryAddOrder(7, 1L, 100_0000L);
        // The replacement's pre-trade check re-counted the order at its new notional.
        openOrderTracker.tryReplaceOrder(1L, 150_0000L);
        firmOpenOrderTracker.tryReplaceOrder(7, 1L, 150_0000L);
        assertThat(openOrderTracker.getExposure()).isEqualTo(150_0000L);
        assertThat(firmOpenOrderTracker.exposureOf(7)).isEqualTo(150_0000L);
        order.beginRequest(true, "RPL-1", true, 100_0000L, true, 100_0000L);

        handler.undoRequest(order, java.util.Objects.requireNonNull(order.pendingRequest()));

        assertThat(openOrderTracker.notionalOf(1L)).isEqualTo(100_0000L);
        assertThat(openOrderTracker.getExposure()).isEqualTo(100_0000L);
        assertThat(openOrderTracker.getRestingCount()).isEqualTo(1);
        assertThat(firmOpenOrderTracker.notionalOf(1L)).isEqualTo(100_0000L);
        assertThat(firmOpenOrderTracker.exposureOf(7)).isEqualTo(100_0000L);
    }

    @Test
    void undoRequest_changesNothing_forARequestThatAddedNoExposure() {
        MutableOrderContext order = new MutableOrderContext(new OrderContext(
                1L, "ORD-1", 1, 1, 0, 0, 0, 10_000L, 100L, 0L, 0L, 1, 7, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0),
                "AAPL", "ACCT1");
        order.beginRequest(false, "CXL-1");

        handler.undoRequest(order, java.util.Objects.requireNonNull(order.pendingRequest()));

        assertThat(openOrderTracker.notionalOf(1L)).isEqualTo(100_0000L);
        assertThat(openOrderTracker.getExposure()).isEqualTo(100_0000L);
    }

    @Test
    void restoreOrder_removesAnOrderThatWasNotTrackedBeforeTheRequest() {
        openOrderTracker.tryAddOrder(2L, 50_0000L);

        openOrderTracker.restoreOrder(2L, -1L);

        assertThat(openOrderTracker.notionalOf(2L)).isEqualTo(-1L);
        assertThat(openOrderTracker.getExposure()).isEqualTo(100_0000L);
    }

    @Test
    void onEvent_removesOrder_whenExpired() {
        // execType=6 (Expired) — terminal
        handler.onEvent(event(1L, 6, 0L));
        assertThat(openOrderTracker.getRestingCount()).isEqualTo(0);
    }

    @Test
    void onEvent_noOp_whenExecTypeIsReplace() {
        // execType=5 (Replace) — not terminal in isTerminal logic
        handler.onEvent(event(1L, 5, 50L));
        assertThat(openOrderTracker.getRestingCount()).isEqualTo(1);
    }

    @Test
    void onEvent_releasesWithNoOrderContext_whenCtxNotFound() {
        // orderId=999 not in store — firm exposure release skipped; no exception
        handler.onEvent(event(999L, 3, 0L));
        // openOrderTracker.removeOrder(999) is a no-op (idempotent)
        assertThat(openOrderTracker.getRestingCount()).isEqualTo(1); // order 1 still there
    }

    @Test
    void onEvent_releasesFirmExposure_whenCtxWithFirmIdPresent() {
        // Seed order context with firmId > 0
        OrderContext immutable = new OrderContext(
                1L, "C-001", 1, 1, 0, 2, 0, 100_0000L, 10L,
                0L, 0L, 1, 5, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        orderContextStore.put(new MutableOrderContext(immutable, "AAPL", null));

        // firmOpenOrderTracker has no limits so tryAddOrder returns true
        firmOpenOrderTracker.tryAddOrder(5, 1L, 100_0000L * 10L);

        // Full fill — terminal
        handler.onEvent(event(1L, 2, 0L));

        // Verify open order tracker was cleared
        assertThat(openOrderTracker.getRestingCount()).isEqualTo(0);
        assertThat(firmOpenOrderTracker.exposureOf(5)).isZero();
    }

    /// T-0221: the firm release is what the tracker holds for the order, not the order's
    /// original price times quantity, and needs no order context.
    @Test
    void onEvent_releasesWhatIsTrackedForTheOrder_afterReplaces_andWithoutAnOrderContext() {
        firmOpenOrderTracker.tryAddOrder(5, 1L, 100_0000L);
        // Two accepted replaces: 100 -> 250 -> 180.
        for (long notional : new long[] {250_0000L, 180_0000L}) {
            openOrderTracker.tryReplaceOrder(1L, notional);
            firmOpenOrderTracker.tryReplaceOrder(5, 1L, notional);
        }
        assertThat(openOrderTracker.getExposure()).isEqualTo(180_0000L);
        assertThat(firmOpenOrderTracker.exposureOf(5)).isEqualTo(180_0000L);

        handler.onEvent(event(1L, 3, 0L)); // cancelled; no context in the store

        assertThat(openOrderTracker.getExposure()).isZero();
        assertThat(firmOpenOrderTracker.exposureOf(5)).isZero();
    }

    /// T-0221: a partial fill releases nothing; the fill that completes the order releases
    /// all that is tracked for it.
    @Test
    void onEvent_partialFillsKeepTheExposure_andTheFinalFillReleasesAllOfIt() {
        firmOpenOrderTracker.tryAddOrder(5, 1L, 100_0000L);

        handler.onEvent(event(1L, 1, 60L));
        handler.onEvent(event(1L, 1, 20L));
        assertThat(openOrderTracker.getExposure()).isEqualTo(100_0000L);
        assertThat(firmOpenOrderTracker.exposureOf(5)).isEqualTo(100_0000L);

        handler.onEvent(event(1L, 2, 0L));
        assertThat(openOrderTracker.getExposure()).isZero();
        assertThat(firmOpenOrderTracker.exposureOf(5)).isZero();
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private static MatchingEvent event(final long orderId, final int execType, final long leavesQty) {
        return new MatchingEvent() {
            @Override public int eventType()            { return 1; }
            @Override public long orderId()             { return orderId; }
            @Override public int execType()             { return execType; }
            @Override public long fillPrice()           { return 0L; }
            @Override public long fillQuantity()        { return 0L; }
            @Override public long leavesQuantity()      { return leavesQty; }
            @Override public long cumulativeQuantity()  { return 0L; }
            @Override public long eventSeqNo()          { return 0L; }
            @Override public long receiptTimestampNs()  { return 0L; }
            @Override public long executionTimestampNs(){ return 0L; }
            @Override public String clOrdId()           { return ""; }
        };
    }

    /// A refused cancel (2) or cancel/replace (3): `REJECTED` with the refusal marker.
    private record Refusal(long orderId, int refusedCommandType) implements MatchingEvent {
        @Override public int eventType()            { return 1; }
        @Override public int execType()             { return 4; }
        @Override public long fillPrice()           { return 0L; }
        @Override public long fillQuantity()        { return 0L; }
        @Override public long leavesQuantity()      { return 0L; }
        @Override public long cumulativeQuantity()  { return 0L; }
        @Override public long eventSeqNo()          { return 0L; }
        @Override public long receiptTimestampNs()  { return 0L; }
        @Override public long executionTimestampNs(){ return 0L; }
        @Override public String clOrdId()           { return ""; }
        @Override public int refusalReason()        { return 2; }
    }
}
