/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderContext;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class ExposureReleaseHandlerTest {

    private OpenOrderTrackers openOrderTracker;
    private FirmOpenOrderTracker firmOpenOrderTracker;
    private OrderContextStore orderContextStore;
    private ExposureReleaseHandler handler;

    @BeforeEach
    void setUp() {
        openOrderTracker = new OpenOrderTrackers(Long.MAX_VALUE);
        firmOpenOrderTracker = new FirmOpenOrderTracker(null);
        orderContextStore = new OrderContextStore();
        handler = new ExposureReleaseHandler(openOrderTracker, firmOpenOrderTracker);

        // Pre-add order 1 so removal is observable
        openOrderTracker.tryAddOrder(1, 1L, 100_0000L);
    }

    @Test
    @DisplayName("on event no op when non terminal exec type")
    void onEventNoOpWhenNonTerminalExecType() {
        // execType=0 (New) — not terminal
        handler.onEvent(event(1L, 0, 100L));
        assertThat(openOrderTracker.ordersTracked()).isEqualTo(1);
    }

    @Test
    @DisplayName("on event no op when partial fill with leaves qty greater than zero")
    void onEventNoOpWhenPartialFillWithLeavesQtyGreaterThanZero() {
        // execType=1 (PartialFill), leavesQty>0 — not terminal
        handler.onEvent(event(1L, 1, 50L));
        assertThat(openOrderTracker.ordersTracked()).isEqualTo(1);
    }

    @Test
    @DisplayName("on event removes order when full fill")
    void onEventRemovesOrderWhenFullFill() {
        // execType=2 (Fill), leavesQty=0 — terminal
        handler.onEvent(event(1L, 2, 0L));
        assertThat(openOrderTracker.ordersTracked()).isEqualTo(0);
    }

    @Test
    @DisplayName("on event removes order when cancelled")
    void onEventRemovesOrderWhenCancelled() {
        // execType=3 (Cancelled) — terminal
        handler.onEvent(event(1L, 3, 50L));
        assertThat(openOrderTracker.ordersTracked()).isEqualTo(0);
    }

    @Test
    @DisplayName("on event removes order when rejected")
    void onEventRemovesOrderWhenRejected() {
        // execType=4 (Rejected) — terminal
        handler.onEvent(event(1L, 4, 0L));
        assertThat(openOrderTracker.ordersTracked()).isEqualTo(0);
    }

    @Test
    @DisplayName("on event keeps the order when a cancel or replace is refused")
    void onEventKeepsTheOrderWhenACancelOrReplaceIsRefused() {
        // T-0219: execType=4 with a refused command type is a refusal of the request, not
        // the end of the order, which is still resting.
        for (final int refused : new int[] {2, 3}) {
            handler.onEvent(new Refusal(1L, refused));
            assertThat(openOrderTracker.ordersTracked()).isEqualTo(1);
            assertThat(openOrderTracker.notionalOf(1L)).isEqualTo(100_0000L);
        }
    }

    @Test
    @DisplayName("undo request puts the orders exposure back after a refused replace")
    void undoRequestPutsTheOrdersExposureBackAfterARefusedReplace() {
        MutableOrderContext order = new MutableOrderContext(new OrderContext(
                1L, "ORD-1", 1, 1, 0, 0, 0, 10_000L, 100L, 0L, 0L, 1, 7, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0),
                "AAPL", "ACCT1");
        firmOpenOrderTracker.tryAddOrder(7, 1L, 100_0000L);
        // The replacement's pre-trade check re-counted the order at its new notional.
        openOrderTracker.tryReplaceOrder(1, 1L, 150_0000L);
        firmOpenOrderTracker.tryReplaceOrder(7, 1L, 150_0000L);
        assertThat(openOrderTracker.exposureOf(1)).isEqualTo(150_0000L);
        assertThat(firmOpenOrderTracker.exposureOf(7)).isEqualTo(150_0000L);
        order.beginRequest(true, "RPL-1", true, 100_0000L, true, 100_0000L);

        handler.undoRequest(order, java.util.Objects.requireNonNull(order.pendingRequest()));

        assertThat(openOrderTracker.notionalOf(1L)).isEqualTo(100_0000L);
        assertThat(openOrderTracker.exposureOf(1)).isEqualTo(100_0000L);
        assertThat(openOrderTracker.ordersTracked()).isEqualTo(1);
        assertThat(firmOpenOrderTracker.notionalOf(1L)).isEqualTo(100_0000L);
        assertThat(firmOpenOrderTracker.exposureOf(7)).isEqualTo(100_0000L);
    }

    @Test
    @DisplayName("undo request changes nothing for a request that added no exposure")
    void undoRequestChangesNothingForARequestThatAddedNoExposure() {
        MutableOrderContext order = new MutableOrderContext(new OrderContext(
                1L, "ORD-1", 1, 1, 0, 0, 0, 10_000L, 100L, 0L, 0L, 1, 7, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0),
                "AAPL", "ACCT1");
        order.beginRequest(false, "CXL-1");

        handler.undoRequest(order, java.util.Objects.requireNonNull(order.pendingRequest()));

        assertThat(openOrderTracker.notionalOf(1L)).isEqualTo(100_0000L);
        assertThat(openOrderTracker.exposureOf(1)).isEqualTo(100_0000L);
    }

    @Test
    @DisplayName("restore order removes an order that was not tracked before the request")
    void restoreOrderRemovesAnOrderThatWasNotTrackedBeforeTheRequest() {
        openOrderTracker.tryAddOrder(1, 2L, 50_0000L);

        openOrderTracker.restoreOrder(2L, -1L);

        assertThat(openOrderTracker.notionalOf(2L)).isEqualTo(-1L);
        assertThat(openOrderTracker.exposureOf(1)).isEqualTo(100_0000L);
    }

    @Test
    @DisplayName("on event removes order when expired")
    void onEventRemovesOrderWhenExpired() {
        // execType=6 (Expired) — terminal
        handler.onEvent(event(1L, 6, 0L));
        assertThat(openOrderTracker.ordersTracked()).isEqualTo(0);
    }

    @Test
    @DisplayName("on event no op when exec type is replace")
    void onEventNoOpWhenExecTypeIsReplace() {
        // execType=5 (Replace) — not terminal in isTerminal logic
        handler.onEvent(event(1L, 5, 50L));
        assertThat(openOrderTracker.ordersTracked()).isEqualTo(1);
    }

    @Test
    @DisplayName("on event releases with no order context when ctx not found")
    void onEventReleasesWithNoOrderContextWhenCtxNotFound() {
        // orderId=999 not in store — firm exposure release skipped; no exception
        handler.onEvent(event(999L, 3, 0L));
        // openOrderTracker.removeOrder(999) is a no-op (idempotent)
        assertThat(openOrderTracker.ordersTracked()).isEqualTo(1); // order 1 still there
    }

    @Test
    @DisplayName("on event releases firm exposure when ctx with firm id present")
    void onEventReleasesFirmExposureWhenCtxWithFirmIdPresent() {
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
        assertThat(openOrderTracker.ordersTracked()).isEqualTo(0);
        assertThat(firmOpenOrderTracker.exposureOf(5)).isZero();
    }

    /// T-0221: the firm release is what the tracker holds for the order, not the order's
    /// original price times quantity, and needs no order context.
    @Test
    @DisplayName("on event releases what is tracked for the order after replaces and without an order context")
    void onEventReleasesWhatIsTrackedForTheOrderAfterReplacesAndWithoutAnOrderContext() {
        firmOpenOrderTracker.tryAddOrder(5, 1L, 100_0000L);
        // Two accepted replaces: 100 -> 250 -> 180.
        for (final long notional : new long[] {250_0000L, 180_0000L}) {
            openOrderTracker.tryReplaceOrder(1, 1L, notional);
            firmOpenOrderTracker.tryReplaceOrder(5, 1L, notional);
        }
        assertThat(openOrderTracker.exposureOf(1)).isEqualTo(180_0000L);
        assertThat(firmOpenOrderTracker.exposureOf(5)).isEqualTo(180_0000L);

        handler.onEvent(event(1L, 3, 0L)); // cancelled; no context in the store

        assertThat(openOrderTracker.exposureOf(1)).isZero();
        assertThat(firmOpenOrderTracker.exposureOf(5)).isZero();
    }

    /// T-0221: a partial fill releases nothing; the fill that completes the order releases
    /// all that is tracked for it.
    @Test
    @DisplayName("on event partial fills keep the exposure and the final fill releases all of it")
    void onEventPartialFillsKeepTheExposureAndTheFinalFillReleasesAllOfIt() {
        firmOpenOrderTracker.tryAddOrder(5, 1L, 100_0000L);

        handler.onEvent(event(1L, 1, 60L));
        handler.onEvent(event(1L, 1, 20L));
        assertThat(openOrderTracker.exposureOf(1)).isEqualTo(100_0000L);
        assertThat(firmOpenOrderTracker.exposureOf(5)).isEqualTo(100_0000L);

        handler.onEvent(event(1L, 2, 0L));
        assertThat(openOrderTracker.exposureOf(1)).isZero();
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
