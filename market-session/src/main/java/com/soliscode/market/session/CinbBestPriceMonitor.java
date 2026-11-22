/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.features.ExecInstFlags;

/// T-0046 — Runtime enforcement of FIX `ExecInst='d' (CINB / Cancel If Not Best)`.
///
/// Subscribes to [BestPriceCache] as the single
/// [BestPriceCache.BestPriceChangeListener]. On every best-bid or
/// best-ask change for an instrument, reads the instrument's CINB orders
/// from [OrderContextStore] via [OrderContextStore#enumerateCinbByInstrument]
/// (T-0346: only those, never the whole store) and identifies the resting
/// ones whose limit price is no longer at the best on their side. Each such order is:
///
/// 1. Stamped with `cancelText="CINB: no longer at best"` so the
///    eventual `ExecutionReport ExecType=4 (Cancelled)` carries the
///    canonical reason in FIX tag 58.
/// 2. Dispatched as a `Cancel` matching command via the singleton
///    [SessionDispatcher], which routes to the correct matching shard.
///
/// **Idempotency.** The `cancelText` field doubles as a "cancel
/// dispatched" marker: an order whose text is already set is skipped,
/// so a repeated best-price change cannot dispatch a second
/// Cancel for the same order. Orders that are currently pending a
/// cancel/replace are also skipped to avoid colliding with the
/// in-flight replace.
///
/// **Threading.** `BestPriceCache.update` is called from the outbound
/// event poller's thread as it reads matching's `BEST_PRICES` events
/// (T-0323), so [#onBestPriceChange] runs there. It reads the order
/// contexts (safe for concurrent readers) and sends each cancel as a
/// new command through the session dispatcher, as the GTD expiry
/// monitor does from its own thread.
///
/// Singleton — wired by `SessionConfiguration` alongside
/// [BestPriceCache] and [OrderContextStore].
public final class CinbBestPriceMonitor implements BestPriceCache.BestPriceChangeListener {

    /// Canonical reject text emitted on the `ExecutionReport ExecType=4`
    /// for orders cancelled by this monitor. Stable for clients that
    /// grep on it.
    public static final String CANCEL_REASON_TEXT = "CINB: no longer at best";

    private static final Logger LOG = LoggerFactory.getLogger(CinbBestPriceMonitor.class);

    /// Side wire values mirror `com.soliscode.market.api.Side`.
    private static final int SIDE_BUY  = 0;
    private static final int SIDE_SELL = 1;

    /// Builds and dispatches a session-originated Cancel command for
    /// the given order. Implemented in production by chaining
    /// the QFJ {@code FIXTranslator#buildCancel} into [SessionDispatcher#dispatch];
    /// tests supply a recording lambda. Keeps the monitor free of the
    /// heavy `FIXTranslator` constructor in unit-test setUp.
    @FunctionalInterface
    public interface CancelDispatcher {
        /// Dispatches a cancel command for the identified order.
        ///
        /// @param sessionId    the order's session identifier
        /// @param instrumentId the order's instrument identifier
        /// @param orderId      the server-assigned order identifier
        /// @return `true` if the cancel was accepted by the matching-layer
        ///         inbound queue; `false` on backpressure
        boolean dispatchCancel(int sessionId, int instrumentId, long orderId);
    }

    private final OrderContextStore orderContextStore;
    private final CancelDispatcher cancelDispatcher;

    /// Pre-allocated scratch list reused across `onBestPriceChange`
    /// calls so a quiet listener fires no garbage. Cleared at the top
    /// of each invocation.
    private final List<MutableOrderContext> toCancel = new ArrayList<>(8);

    /// The best prices of the change being handled, for [#examine]; poller thread only.
    private long changeBestBid;
    private long changeBestAsk;
    /// Bound once, so that a best-price change on an instrument without CINB orders allocates
    /// nothing (T-0346).
    private final Consumer<MutableOrderContext> examiner = this::examine;

    /// Constructs the monitor.
    ///
    /// @param orderContextStoreArg shared session-layer order store
    /// @param cancelDispatcherArg  builds and dispatches the Cancel for each
    ///                          off-best CINB order; production wiring is
    ///                          `(s,i,o) -> dispatcher.dispatch(translator.buildCancel(s,i,o))`
    public CinbBestPriceMonitor(final OrderContextStore orderContextStoreArg,
                                 final CancelDispatcher cancelDispatcherArg) {
        this.orderContextStore = orderContextStoreArg;
        this.cancelDispatcher = cancelDispatcherArg;
    }

    @Override
    public void onBestPriceChange(final int instrumentId, final long newBestBid, final long newBestAsk) {
        toCancel.clear();
        changeBestBid = newBestBid;
        changeBestAsk = newBestAsk;
        orderContextStore.enumerateCinbByInstrument(instrumentId, examiner);

        if (toCancel.isEmpty()) {
            return;
        }
        for (final MutableOrderContext ctx : toCancel) {
            boolean sent = cancelDispatcher.dispatchCancel(
                    ctx.sessionId(), ctx.instrumentId(), ctx.orderId());
            if (!sent) {
                // Inbound queue full — roll back the marker so a later
                // best-price change can retry. The order is still on
                // the book and the matching layer never saw the Cancel.
                ctx.setCancelText(null);
                LOG.warn("CINB cancel dispatch dropped for orderId={} instrument={}: "
                        + "matching-layer queue full", ctx.orderId(), instrumentId);
            }
        }
        toCancel.clear();
    }

    /// Marks an open CINB order for cancelling if it is no longer at the best.
    private void examine(final MutableOrderContext ctx) {
        if ((ctx.execInst() & ExecInstFlags.CINB) == 0) {
            return;
        }
        if (ctx.cancelText() != null) {
            // Already dispatched a Cancel for this order in a prior
            // listener fire; matching-layer ack pending.
            return;
        }
        if (ctx.isPendingReplace()) {
            // Don't fight an in-flight cancel/replace; the replace
            // path resolves the order's lifecycle on its own.
            return;
        }
        if (isNoLongerAtBest(ctx, changeBestBid, changeBestAsk)) {
            ctx.setCancelText(CANCEL_REASON_TEXT);
            toCancel.add(ctx);
        }
    }

    /// Returns `true` when the order's limit price is no longer at or
    /// better than the current best on its side. Empty book sides (best
    /// price == 0) are treated as "no contra liquidity" and never
    /// trigger a cancel — an order resting alone at the top of its side
    /// remains at the best by definition.
    private static boolean isNoLongerAtBest(final MutableOrderContext ctx,
                                             final long newBestBid, final long newBestAsk) {
        if (ctx.side() == SIDE_BUY) {
            return newBestBid > 0 && ctx.price() < newBestBid;
        }
        if (ctx.side() == SIDE_SELL) {
            return newBestAsk > 0 && ctx.price() > newBestAsk;
        }
        return false;
    }
}
