/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.List;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;

import org.agrona.collections.Long2ObjectHashMap;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.KillSwitchScope;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.RealTime;

/// T-0587 (ADR 059, section 3) — the second sweep: this gateway cancels its own orders that landed in
/// a shard after the shard's record of a block, and ends its own suspended orders of a firm under
/// `cancel-all` or `halt`.
///
/// **The rule.** A shard `S` holds a target blocked from record `R` without a break ([LogBlocks]):
/// a kill switch of the order's session, firm or account, or the order's firm at `reject-new` or
/// stronger. Each of the gateway's own orders whose acceptance record in `S` comes after `R` was
/// admitted before the gateway knew of the block, and would have been refused in log order: it is
/// cancelled at once, **as a venue cancel** (as [GtdExpiryMonitor] cancels an expired order: not
/// through step 0 or the client's request checks, so `halt` does not stop it), with the text
/// [#KILL_SWITCH_TEXT] or [#BREACH_LEVEL_TEXT] on its `Cancelled` report ([MutableOrderContext#cancelText]).
///
/// - **A cancel that cannot be dispatched** (the queue is full) is kept and tried again until it is
///   sent, the order closes or `S` no longer blocks the target as it did.
/// - **A cancel the engine refuses** while the client's replace is outstanding is sent again when the
///   replace is answered, while the order is open and still blocked; refused otherwise with the order
///   still open (a cancel freeze), it is tried again after a pause, as an expiry is.
/// - **At a read-back** the same rule runs over the orders read back, by their origin records
///   ([#sweepReadBack]).
///
/// Thread safety: the outbound poller's thread, a read-back's thread before the poller is given an
/// event, and the order-entry thread's check of each suspended order it sends ([#onSuspendedSent]);
/// the methods that change the sweep's entries are serialised on this object. The poller's check of
/// each acceptance, and the order-entry thread's check, take no lock and allocate nothing unless a
/// block covers the order.
public final class BlockSweep {

    /// The text of a sweep's cancel for a kill switch.
    public static final String KILL_SWITCH_TEXT = "Kill switch";
    /// The text of a sweep's cancel, and of a suspended order's end, for a breach level.
    public static final String BREACH_LEVEL_TEXT = "Breach level";

    private static final Logger LOG = LoggerFactory.getLogger(BlockSweep.class);
    /// How long after a failed or refused cancel the sweep tries it again.
    private static final long RETRY_NANOS = 100_000_000L;

    /// Ends a suspended order of this gateway: its end entry in the order's shard
    /// ([SessionDispatcher#dispatchSuspendedEnd] with no client `ClOrdID`).
    @FunctionalInterface
    public interface SuspendedEnder {
        /// Sends the end of a suspended order.
        ///
        /// @param instrumentId the order's instrument
        /// @param orderId the order
        /// @return `true` if the shard took the entry
        boolean end(int instrumentId, long orderId);
    }

    /// Where a swept order's cancel is.
    private enum Stage {
        /// Sent, not yet answered.
        SENT,
        /// To be sent at [Swept#retryAt].
        RETRY,
        /// Refused while the client's replace was outstanding: sent again when it is answered.
        AFTER_REPLACE
    }

    /// An order the sweep cancels: the shard and record of its acceptance.
    private static final class Swept {
        private final long orderId;
        private final int shard;
        private final long record;
        private Stage stage = Stage.SENT;
        private long retryAt;
        /// The text this sweep put on the order as its cancel marker, from a cancel that was sent;
        /// `null` while it has put none ([#send] restores the marker of a cancel not sent).
        private @Nullable String marker;

        Swept(final long orderIdArg, final int shardArg, final long recordArg) {
            this.orderId = orderIdArg;
            this.shard = shardArg;
            this.record = recordArg;
        }
    }

    private final LogBlocks blocks;
    private final OrderContextStore store;
    private final CinbBestPriceMonitor.CancelDispatcher cancels;
    private final SuspendedEnder suspendedEnds;
    private final LongSupplier clock;
    private volatile LongConsumer suspendedEnded = orderId -> { };
    private volatile LongConsumer suspendedReleased = orderId -> { };
    /// The orders being swept, by id. Guarded by `this`.
    private final Long2ObjectHashMap<Swept> swept = new Long2ObjectHashMap<>();
    /// Suspended orders whose end was not taken, by id to their firm. Guarded by `this`.
    private final Long2ObjectHashMap<Integer> suspendedRetries = new Long2ObjectHashMap<>();
    /// Whether any entry is kept: the poller's lock-free fast path.
    private volatile boolean pending;
    private volatile long nextRetry = Long.MAX_VALUE;

    /// Creates the sweep.
    ///
    /// @param blocksArg the shards' records
    /// @param storeArg the gateway's own orders
    /// @param cancelsArg dispatches a venue cancel of an order
    /// @param suspendedEndsArg sends a suspended order's end
    /// @param clockArg a monotonic clock in nanoseconds, for the retries
    public BlockSweep(final LogBlocks blocksArg, final OrderContextStore storeArg,
            final CinbBestPriceMonitor.CancelDispatcher cancelsArg, final SuspendedEnder suspendedEndsArg,
            final LongSupplier clockArg) {
        this.blocks = blocksArg;
        this.store = storeArg;
        this.cancels = cancelsArg;
        this.suspendedEnds = suspendedEndsArg;
        this.clock = clockArg;
    }

    /// Sets what is told of each suspended order the sweep ends ([GtdExpiryMonitor#suspendedEnded]:
    /// its expiry then sends nothing).
    ///
    /// @param listener is given the order id
    public void setSuspendedEnded(final LongConsumer listener) {
        this.suspendedEnded = listener;
    }

    /// T-0587 review (ADR 059, section 5): sets what releases a suspended order's counts once the
    /// sweep has ended it ([ExposureReleaseHandler#releaseOrder]: the session's and the firm's open
    /// exposure and the resting-order counts). The engine never had the order, so no `Cancelled`
    /// event releases them; the sweep closes the order's context and calls this once, when its end is
    /// taken.
    ///
    /// @param releaser is given the order id; it must be safe on any of the sweep's threads
    public void setSuspendedReleased(final LongConsumer releaser) {
        this.suspendedReleased = releaser;
    }

    /// {@return the shards' records this sweep reads}
    public LogBlocks blocks() {
        return blocks;
    }

    /// Why a shard's block covers an order accepted at a record: a kill switch of its session, firm
    /// or account, or its firm refusing new orders, from a record before it.
    ///
    /// @return the cancel's text, or `null` when the order is not covered
    private @Nullable String reason(final LogBlocks.View view, final MutableOrderContext ctx, final int shard,
            final long record) {
        if (before(view.killSwitchSince(shard, KillSwitchScope.SESSION, ctx.sessionId()), record)
                || (ctx.firmId() != 0 && before(view.killSwitchSince(shard, KillSwitchScope.FIRM, ctx.firmId()),
                        record))
                || (ctx.accountId() != 0
                        && before(view.killSwitchSince(shard, KillSwitchScope.ACCOUNT, ctx.accountId()), record))) {
            return KILL_SWITCH_TEXT;
        }
        if (ctx.firmId() != 0 && before(view.refusingSince(shard, ctx.firmId()), record)) {
            return BREACH_LEVEL_TEXT;
        }
        return null;
    }

    private static boolean before(final long since, final long record) {
        return since != LogBlocks.NOT_BLOCKED && since < record;
    }

    private static boolean isOpen(final @Nullable MutableOrderContext ctx) {
        return ctx != null && ctx.leavesQty() > 0 && ctx.closedStatus() == 0;
    }

    /// One of this gateway's own orders was accepted, at a record of a shard (its first report): it
    /// is cancelled at once if the shard held its target blocked from an earlier record. No lock and
    /// no allocation when no shard holds a block.
    ///
    /// @param ctx the order
    /// @param shard the shard
    /// @param record the record of its acceptance
    public void onAccepted(final MutableOrderContext ctx, final int shard, final long record) {
        LogBlocks.View view = blocks.view();
        if (view.isEmpty()) {
            return;
        }
        String text = reason(view, ctx, shard, record);
        if (text != null) {
            sweep(ctx, shard, record, text);
        }
    }

    private synchronized void sweep(final MutableOrderContext ctx, final int shard, final long record,
            final String text) {
        if (swept.containsKey(ctx.orderId())) {
            return;
        }
        Swept entry = new Swept(ctx.orderId(), shard, record);
        swept.put(ctx.orderId(), entry);
        pending = true;
        LOG.warn("{}: order {} of session {} was accepted at record {} of shard {}, after the block: cancelled",
                text, ctx.orderId(), ctx.sessionId(), record, shard);
        send(ctx, entry, text);
    }

    /// Sends a swept order's cancel; one that is not taken is tried again later.
    ///
    /// The text is the order's cancel marker ([MutableOrderContext#cancelText]), which
    /// [CinbBestPriceMonitor] reads as a cancel in flight: it is set before the dispatch (so the
    /// `Cancelled` report finds it) and put back as it was if the cancel is not taken (T-0587 review).
    private void send(final MutableOrderContext ctx, final Swept entry, final String text) {
        String previous = ctx.cancelText();
        ctx.setCancelText(text);
        if (cancels.dispatchCancel(ctx.sessionId(), ctx.instrumentId(), ctx.orderId())) {
            entry.stage = Stage.SENT;
            entry.marker = text;
            return;
        }
        ctx.setCancelText(previous);
        LOG.error("The sweep's cancel of order {} was not sent (queue full): tried again", ctx.orderId());
        retryLater(entry);
    }

    /// The sweep abandons an open order's cancel that was refused or is kept for a retry: a marker it
    /// put there, and that is still there, is cleared, so that the order is not taken for one with a
    /// cancel in flight (T-0587 review).
    private static void dropMarker(final MutableOrderContext ctx, final Swept entry) {
        String marker = entry.marker;
        if (marker != null && marker.equals(ctx.cancelText()) && isOpen(ctx)) {
            ctx.setCancelText(null);
        }
        entry.marker = null;
    }

    private void retryLater(final Swept entry) {
        entry.stage = Stage.RETRY;
        entry.retryAt = clock.getAsLong() + RETRY_NANOS;
        nextRetry = Math.min(nextRetry, entry.retryAt);
    }

    /// An order's event: a closed order is no longer swept, and a replace's answer sends a cancel that
    /// waited for it.
    ///
    /// @param event the event
    /// @param ctx the order, or `null`
    public void onEvent(final MatchingEvent event, final @Nullable MutableOrderContext ctx) {
        if (!pending) {
            return;
        }
        int execType = event.execType();
        if (execType == ExecType.REPLACE.wireValue()) {
            onReplaceAnswered(event.orderId());
        } else if (execType == ExecType.CANCELLED.wireValue() || execType == ExecType.REJECTED.wireValue()
                || execType == ExecType.EXPIRED.wireValue() || !isOpen(ctx)) {
            forgetOrder(event.orderId());
        }
    }

    private synchronized void forgetOrder(final long orderId) {
        swept.remove(orderId);
        suspendedRetries.remove(orderId);
        pending = !swept.isEmpty() || !suspendedRetries.isEmpty();
    }

    /// The engine refused a cancel the venue made for an order.
    ///
    /// @param orderId the order
    /// @param stillOpen whether the refusal leaves the order open
    /// @param ctx the order, or `null`
    public synchronized void onRefusal(final long orderId, final boolean stillOpen,
            final @Nullable MutableOrderContext ctx) {
        Swept entry = swept.get(orderId);
        if (entry == null || entry.stage != Stage.SENT) {
            return;
        }
        if (!stillOpen || !isOpen(ctx)) {
            forgetOrder(orderId);
        } else if (ctx != null && ctx.pendingRequest() != null) {
            entry.stage = Stage.AFTER_REPLACE; // sent again when the replace is answered
        } else {
            retryLater(entry);
        }
    }

    /// The client's replace of an order was answered (applied or refused): a cancel that waited for
    /// it is sent again, while the order is open and its shard still blocks it.
    ///
    /// @param orderId the order
    public synchronized void onReplaceAnswered(final long orderId) {
        Swept entry = swept.get(orderId);
        if (entry != null && entry.stage == Stage.AFTER_REPLACE) {
            resend(orderId, entry);
        }
    }

    /// Sends again what is due: the cancels not sent, and the suspended orders' ends not taken. Called
    /// on the poller's thread between two events; nothing to do costs one volatile read.
    public void retryDue() {
        if (!pending || clock.getAsLong() < nextRetry) {
            return;
        }
        retryNow();
    }

    private synchronized void retryNow() {
        long now = clock.getAsLong();
        nextRetry = Long.MAX_VALUE;
        List<Swept> due = new ArrayList<>();
        for (final Swept entry : swept.values()) {
            if (entry.stage == Stage.RETRY && entry.retryAt <= now) {
                due.add(entry);
            } else if (entry.stage == Stage.RETRY) {
                nextRetry = Math.min(nextRetry, entry.retryAt);
            }
        }
        for (final Swept entry : due) {
            resend(entry.orderId, entry);
        }
        retrySuspended();
        pending = !swept.isEmpty() || !suspendedRetries.isEmpty();
    }

    /// Sends a kept cancel again if the order is open and its shard still blocks it as it did.
    private void resend(final long orderId, final Swept entry) {
        MutableOrderContext ctx = store.get(orderId);
        if (ctx == null) {
            forgetOrder(orderId); // gone
            return;
        }
        String text = isOpen(ctx) ? reason(blocks.view(), ctx, entry.shard, entry.record) : null;
        if (text == null) {
            dropMarker(ctx, entry); // closed, or released in that shard: no cancel of the sweep's is in flight
            forgetOrder(orderId);
            return;
        }
        send(ctx, entry, text);
    }

    // -------------------------------------------------------------------------
    // Suspended orders
    // -------------------------------------------------------------------------

    /// The poller read `cancel-all` or `halt` for a firm: its own suspended orders of that firm end,
    /// as a client's cancel ends one (the engine never saw them, so no cancel of the block reaches
    /// them; ADR 059, section 5).
    ///
    /// @param firmId the firm
    /// @return how many orders' ends were sent
    public synchronized int endSuspended(final int firmId) {
        List<MutableOrderContext> theirs = new ArrayList<>();
        store.forEach(ctx -> {
            // Only an order whose entry is dispatched: its end must follow it. One whose entry is not
            // yet dispatched is ended by the order-entry thread's own check ([#onSuspendedSent]).
            if (ctx.isSuspended() && ctx.isSuspendedEntrySent() && ctx.firmId() == firmId && isOpen(ctx)
                    && !ctx.isCancelRequested()) {
                theirs.add(ctx);
            }
        });
        int ended = 0;
        for (final MutableOrderContext ctx : theirs) {
            if (endOne(ctx, firmId)) {
                ended++;
            }
        }
        if (ended > 0) {
            LOG.warn("Breach level: firm {} is at cancel-all or halt: {} suspended orders ended", firmId, ended);
        }
        return ended;
    }

    /// T-0587 review (ADR 059, section 5): a suspended order's entry was just dispatched, on the
    /// order-entry thread, after the order was stored and marked ([MutableOrderContext#markSuspendedEntrySent]).
    /// If its firm is now at `cancel-all` or `halt` it is ended as [#endSuspended] ends one, its end
    /// after its entry. No lock and no allocation unless the firm cancels: one volatile read and one
    /// map lookup.
    ///
    /// **Why the scan and this check together end every such order.** The order passed step 0 before
    /// the poller published the cancelling state, or it would have been refused. The poller then (1)
    /// publishes the state in [LogBlocks]' view (a volatile write) and then (2) scans the store for
    /// suspended orders whose entry was dispatched (a volatile read of each order's mark). This thread
    /// (a) stores the order and marks its entry dispatched (a volatile write) and then (b) reads the
    /// view (a volatile read). Volatile accesses are in one total order consistent with each thread's
    /// program order: if (b) does not see (1), then (b) comes before (1), so (a) comes before (2) and
    /// the scan sees the stored, marked order; otherwise (b) sees the state and ends it here. Both may
    /// see it: [#endLate] and [#endSuspended] hold this object's lock and end only an order that is not
    /// yet cancel-requested, which a taken end sets, so it is ended once.
    ///
    /// @param ctx the suspended order
    public void onSuspendedSent(final MutableOrderContext ctx) {
        int firm = ctx.firmId();
        if (firm != 0 && blocks.view().firmAction(firm).isCancelling()) {
            endLate(ctx, firm);
        }
    }

    private synchronized void endLate(final MutableOrderContext ctx, final int firmId) {
        if (ctx.isSuspended() && isOpen(ctx) && !ctx.isCancelRequested() && endOne(ctx, firmId)) {
            LOG.warn("Breach level: firm {} is at cancel-all or halt: suspended order {}, admitted meanwhile, ended",
                    firmId, ctx.orderId());
        }
    }

    /// Sends a suspended order's end; once it is taken the order is closed here, as cancelled, and its
    /// counts released (T-0587 review): no event of the engine's, which never had the order, would
    /// close it, and outside a matching cluster no record is written at all. Called with this object's
    /// lock held, and only for an open order that is not cancel-requested, so an order is closed and
    /// released once.
    ///
    /// T-0587 review: the client's cancel of the same order may run at once on the order-entry thread
    /// ([NewOrderBlocks#endCancelled]), which this lock does not hold back. Each claims the end before
    /// it sends it ([MutableOrderContext#claimSuspendedEnd]): if the client holds the claim the sweep
    /// sends nothing now, and looks again after a pause (the client's end, once taken, marks the order
    /// cancel-requested and the retry drops it; one the shard refused gives the claim back, and the
    /// retry sends the sweep's); an end of the sweep's not taken gives the claim back before it is
    /// tried again.
    private boolean endOne(final MutableOrderContext ctx, final int firmId) {
        if (!ctx.claimSuspendedEnd(MutableOrderContext.END_BY_VENUE)) {
            retrySuspendedLater(ctx.orderId(), firmId); // the client's cancel is ending it
            return false;
        }
        boolean taken = false;
        try {
            taken = suspendedEnds.end(ctx.instrumentId(), ctx.orderId());
        } finally {
            if (!taken) {
                ctx.releaseSuspendedEnd(MutableOrderContext.END_BY_VENUE);
            }
        }
        if (taken) {
            ctx.setCancelRequested(true);
            ctx.setCancelText(BREACH_LEVEL_TEXT);
            ctx.setClosedStatus(MutableOrderContext.CLOSED_CANCELLED);
            store.closed(ctx, RealTime.millis());
            suspendedRetries.remove(ctx.orderId());
            suspendedEnded.accept(ctx.orderId());
            suspendedReleased.accept(ctx.orderId());
            return true;
        }
        LOG.error("The end of suspended order {} for a breach level was not sent: tried again", ctx.orderId());
        retrySuspendedLater(ctx.orderId(), firmId);
        return false;
    }

    private void retrySuspendedLater(final long orderId, final int firmId) {
        suspendedRetries.put(orderId, Integer.valueOf(firmId));
        pending = true;
        long at = clock.getAsLong() + RETRY_NANOS;
        nextRetry = Math.min(nextRetry, at);
    }

    private void retrySuspended() {
        if (suspendedRetries.isEmpty()) {
            return;
        }
        LogBlocks.View view = blocks.view();
        List<Long> ids = new ArrayList<>(suspendedRetries.keySet());
        for (final Long orderId : ids) {
            Integer firm = suspendedRetries.remove(orderId.longValue());
            MutableOrderContext ctx = store.get(orderId);
            if (firm != null && ctx != null && ctx.isSuspended() && isOpen(ctx) && !ctx.isCancelRequested()
                    && view.firmAction(firm).isCancelling()) {
                endOne(ctx, firm);
            }
        }
    }

    // -------------------------------------------------------------------------
    // Read back
    // -------------------------------------------------------------------------

    /// One open order of a read-back's answer, after the blocks were installed (ADR 059, section 3):
    /// cancelled if its shard holds its target blocked from a record before its origin; a suspended
    /// order of a firm under `cancel-all` or `halt` ended whatever its origin. Before the acceptor
    /// opens.
    ///
    /// @param orderId the order
    /// @param shard its shard
    /// @param originRecord the first output record of its entry in the shard
    /// @return whether a cancel or an end was sent or kept
    public boolean sweepReadBack(final long orderId, final int shard, final long originRecord) {
        MutableOrderContext ctx = store.get(orderId);
        if (ctx == null || !isOpen(ctx)) {
            return false;
        }
        LogBlocks.View view = blocks.view();
        if (ctx.isSuspended()) {
            if (ctx.firmId() != 0 && view.firmAction(ctx.firmId()).isCancelling() && !ctx.isCancelRequested()) {
                synchronized (this) {
                    endOne(ctx, ctx.firmId());
                }
                return true;
            }
            return false;
        }
        String text = reason(view, ctx, shard, originRecord);
        if (text == null) {
            return false;
        }
        sweep(ctx, shard, originRecord, text);
        return true;
    }

    /// Forgets every entry: a read-back that starts again.
    public synchronized void forget() {
        swept.clear();
        suspendedRetries.clear();
        pending = false;
        nextRetry = Long.MAX_VALUE;
    }

    /// {@return how many orders are being swept (tests and logs)}
    public synchronized int sweeping() {
        return swept.size();
    }

    /// {@return the ids of the orders being swept, ascending (tests)}
    synchronized List<Long> sweptOrders() {
        List<Long> ids = new ArrayList<>(swept.keySet());
        ids.sort(null);
        return ids;
    }
}
