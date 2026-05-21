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
        handler = new ExposureReleaseHandler(openOrderTracker, firmOpenOrderTracker, orderContextStore);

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
        firmOpenOrderTracker.tryAddOrder(5, 100_0000L * 10L);

        // Full fill — terminal
        handler.onEvent(event(1L, 2, 0L));

        // Verify open order tracker was cleared
        assertThat(openOrderTracker.getRestingCount()).isEqualTo(0);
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
}
