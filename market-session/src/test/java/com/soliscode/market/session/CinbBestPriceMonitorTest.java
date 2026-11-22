/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.features.ExecInstFlags;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0046 — Unit tests for [CinbBestPriceMonitor].
///
/// Exercises the listener end-to-end with a real [OrderContextStore]
/// and a recording [CinbBestPriceMonitor.CancelDispatcher]. Covers the
/// AC cases: cancel when no longer at best, no-cancel when still at
/// best, idempotency under repeated triggering, sell-side symmetry,
/// non-CINB orders ignored, and pending-replace orders skipped.
@Tag("unit")
class CinbBestPriceMonitorTest {

    private static final int INSTRUMENT = 1;
    private static final int OTHER_INSTRUMENT = 2;
    private static final int SESSION = 7;

    private OrderContextStore store;
    private RecordingCancelDispatcher dispatcher;
    private BestPriceCache cache;
    private CinbBestPriceMonitor monitor;

    @BeforeEach
    void setUp() {
        store = new OrderContextStore();
        dispatcher = new RecordingCancelDispatcher();
        cache = new BestPriceCache(16);
        monitor = new CinbBestPriceMonitor(store, dispatcher);
        cache.setListener(monitor);
    }

    /// AC-CINB-01 — A CINB BUY whose limit price is below the new best
    /// bid is cancelled: text "CINB: no longer at best" is stamped on
    /// the context for the eventual ER, and a Cancel is dispatched.
    @Test
    @DisplayName("cinb buy below new best cancel dispatched")
    void cinbBuyBelowNewBestCancelDispatched() {
        MutableOrderContext ctx = putBuyCinb(1L, 10000L);

        cache.update(INSTRUMENT, /*bestBid=*/10050L, /*bestAsk=*/10100L);

        assertThat(dispatcher.dispatched).hasSize(1);
        assertThat(dispatcher.dispatched.get(0).orderId).isEqualTo(1L);
        assertThat(dispatcher.dispatched.get(0).sessionId).isEqualTo(SESSION);
        assertThat(dispatcher.dispatched.get(0).instrumentId).isEqualTo(INSTRUMENT);
        assertThat(ctx.cancelText())
                .isEqualTo(CinbBestPriceMonitor.CANCEL_REASON_TEXT);
    }

    /// AC-CINB-02 — A CINB BUY still at the best bid is not cancelled.
    @Test
    @DisplayName("cinb buy still at best no cancel")
    void cinbBuyStillAtBestNoCancel() {
        MutableOrderContext ctx = putBuyCinb(1L, 10000L);

        // Update has bestBid==order price — order is still the best.
        cache.update(INSTRUMENT, 10000L, 10100L);

        assertThat(dispatcher.dispatched).isEmpty();
        assertThat(ctx.cancelText()).isNull();
    }

    /// AC-CINB-03 — A redundant `BestPriceCache.update` (same prices)
    /// does not fire the listener, so no cancel is dispatched.
    @Test
    @DisplayName("redundant update does not refire")
    void redundantUpdateDoesNotRefire() {
        putBuyCinb(1L, 10000L);
        cache.update(INSTRUMENT, 10050L, 10100L); // triggers cancel
        assertThat(dispatcher.dispatched).hasSize(1);

        // Same prices again — listener must not refire.
        cache.update(INSTRUMENT, 10050L, 10100L);
        assertThat(dispatcher.dispatched).hasSize(1);
    }

    /// AC-CINB-04 — Idempotency under genuinely-changing prices: an
    /// order whose `cancelText` is already set is skipped, so a second
    /// triggering update only dispatches one Cancel total.
    @Test
    @DisplayName("repeated triggers dispatch only once")
    void repeatedTriggersDispatchOnlyOnce() {
        putBuyCinb(1L, 10000L);
        cache.update(INSTRUMENT, 10050L, 10100L);
        // Second triggering change (higher bid) — but the order is
        // already marked. No second dispatch.
        cache.update(INSTRUMENT, 10100L, 10200L);

        assertThat(dispatcher.dispatched).hasSize(1);
    }

    /// AC-CINB-05 — Sell-side symmetry. A CINB SELL whose price is
    /// above the new best ask is cancelled.
    @Test
    @DisplayName("cinb sell above new best cancel dispatched")
    void cinbSellAboveNewBestCancelDispatched() {
        MutableOrderContext ctx = putSellCinb(2L, 10100L);

        cache.update(INSTRUMENT, /*bestBid=*/9900L, /*bestAsk=*/10000L);

        assertThat(dispatcher.dispatched).hasSize(1);
        assertThat(dispatcher.dispatched.get(0).orderId).isEqualTo(2L);
        assertThat(ctx.cancelText())
                .isEqualTo(CinbBestPriceMonitor.CANCEL_REASON_TEXT);
    }

    /// Non-CINB orders are ignored even when their price would be off
    /// the best — a plain LIMIT order at the same price as the CINB
    /// buy stays put.
    @Test
    @DisplayName("non cinb order ignored")
    void nonCinbOrderIgnored() {
        MutableOrderContext plainCtx = putBuy(1L, 10000L, /*execInst=*/ExecInstFlags.NONE);
        MutableOrderContext cinbCtx  = putBuy(2L, 10000L, ExecInstFlags.CINB);

        cache.update(INSTRUMENT, 10050L, 10100L);

        // Only the CINB context is cancelled.
        assertThat(dispatcher.dispatched).hasSize(1);
        assertThat(dispatcher.dispatched.get(0).orderId).isEqualTo(2L);
        assertThat(plainCtx.cancelText()).isNull();
        assertThat(cinbCtx.cancelText())
                .isEqualTo(CinbBestPriceMonitor.CANCEL_REASON_TEXT);
    }

    /// A CINB order with `pendingReplace=true` is left alone — the
    /// replace path resolves the order's lifecycle on its own.
    @Test
    @DisplayName("pending replace order skipped")
    void pendingReplaceOrderSkipped() {
        MutableOrderContext ctx = putBuyCinb(1L, 10000L);
        ctx.setPendingReplace(true);

        cache.update(INSTRUMENT, 10050L, 10100L);

        assertThat(dispatcher.dispatched).isEmpty();
        assertThat(ctx.cancelText()).isNull();
    }

    /// Orders for a *different* instrument are not considered.
    @Test
    @DisplayName("other instrument ignored")
    void otherInstrumentIgnored() {
        // CINB BUY on INSTRUMENT (=1).
        putBuyCinb(1L, 10000L);
        // Update is for OTHER_INSTRUMENT (=2) — must not touch order 1.
        cache.update(OTHER_INSTRUMENT, 10050L, 10100L);

        assertThat(dispatcher.dispatched).isEmpty();
    }

    /// Backpressure path: when the dispatcher returns `false`, the
    /// `cancelText` marker is rolled back so a subsequent best-price
    /// change can retry the cancel.
    @Test
    @DisplayName("dispatch backpressure clears marker for retry")
    void dispatchBackpressureClearsMarkerForRetry() {
        dispatcher.alwaysFail = true;
        MutableOrderContext ctx = putBuyCinb(1L, 10000L);

        cache.update(INSTRUMENT, 10050L, 10100L);
        assertThat(dispatcher.dispatched).hasSize(1);
        assertThat(ctx.cancelText()).isNull();

        // Recovery: a subsequent successful change should redispatch.
        dispatcher.alwaysFail = false;
        cache.update(INSTRUMENT, 10100L, 10200L);
        assertThat(dispatcher.dispatched).hasSize(2);
        assertThat(ctx.cancelText())
                .isEqualTo(CinbBestPriceMonitor.CANCEL_REASON_TEXT);
    }

    /// T-0425: a side of the book that empties is no better price, so neither a buy nor a sell is
    /// cancelled for it; a sell at the best ask stays.
    @Test
    @DisplayName("an emptied book side or a sell at the best ask cancels nothing")
    void anEmptiedBookSideOrASellAtTheBestCancelsNothing() {
        MutableOrderContext buy = putBuyCinb(1L, 10000L);
        MutableOrderContext sell = putSellCinb(2L, 10100L);

        cache.update(INSTRUMENT, 0L, 0L);
        cache.update(INSTRUMENT, 9900L, 10100L);

        assertThat(dispatcher.dispatched).isEmpty();
        assertThat(buy.cancelText()).isNull();
        assertThat(sell.cancelText()).isNull();
    }

    /// T-0425: an order whose side is neither buy nor sell is never at or off the best.
    @Test
    @DisplayName("an order of neither side is never cancelled")
    void anOrderOfNeitherSideIsNeverCancelled() {
        put(3L, /*side=*/2, 10000L, ExecInstFlags.CINB, 100L);

        cache.update(INSTRUMENT, 10050L, 9000L);

        assertThat(dispatcher.dispatched).isEmpty();
    }

    // ---- helpers ----

    private MutableOrderContext putBuyCinb(final long orderId, final long price) {
        return putBuy(orderId, price, ExecInstFlags.CINB);
    }

    private MutableOrderContext putSellCinb(final long orderId, final long price) {
        return putSell(orderId, price, ExecInstFlags.CINB);
    }

    private MutableOrderContext putBuy(final long orderId, final long price, final int execInst) {
        return put(orderId, /*side=*/0, price, execInst, /*qty=*/100L);
    }

    private MutableOrderContext putSell(final long orderId, final long price, final int execInst) {
        return put(orderId, /*side=*/1, price, execInst, /*qty=*/100L);
    }

    private MutableOrderContext put(final long orderId, final int side, final long price,
                                     final int execInst, final long qty) {
        OrderContext immutable = new OrderContext(
                orderId, "C-" + orderId, INSTRUMENT, SESSION, side,
                /*orderType=*/0, /*timeInForce=*/0,
                price, qty, /*displayQty=*/0, /*minQty=*/0,
                /*accountId=*/1, /*firmId=*/1,
                /*gtdExpireAt=*/0, /*receiptTimestampNs=*/0,
                /*expireDate=*/null, /*stopPx=*/0,
                /*pegType=*/(byte) 0, /*pegOffset=*/0, /*pegLimitPrice=*/0,
                execInst);
        MutableOrderContext ctx = new MutableOrderContext(immutable, "AAPL", null);
        store.put(ctx);
        return ctx;
    }

    /// Recording stub for the [CinbBestPriceMonitor.CancelDispatcher].
    private static final class RecordingCancelDispatcher
            implements CinbBestPriceMonitor.CancelDispatcher {
        final List<Dispatch> dispatched = new ArrayList<>();
        boolean alwaysFail = false;

        @Override
        public boolean dispatchCancel(final int sessionId, final int instrumentId, final long orderId) {
            dispatched.add(new Dispatch(sessionId, instrumentId, orderId));
            return !alwaysFail;
        }
    }

    private record Dispatch(int sessionId, int instrumentId, long orderId) {}
}
