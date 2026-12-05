/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import org.agrona.collections.LongArrayList;

import com.soliscode.market.api.EntryPolicy;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.Side;

/// Auction-only TIF (`MOO`/`LOO`/`MOC`/`LOC`) staging, drain, residual-expiry,
/// and lifecycle-event emission for one `InstrumentProcessor`. Holds
/// references to the queue, the matching engine, the order manager, the
/// state store, the venue-wide policy, and a routing callback for emitted
/// events; owns no other mutable state.
///
/// Lives outside `InstrumentProcessor` solely to keep that file under the
/// 2,000-line `FileLength` Checkstyle ceiling. Single-threaded: must be
/// invoked only from the owning matching thread.
final class AuctionTifSupport {

    /// Result code returned by `tryNewOrder`.
    static final int NOT_AUCTION = 0;
    /// Caller should continue the existing book/order-manager path.
    static final int BOOK        = 1;
    /// Auction-TIF logic emitted Reject or Accept; caller advances seqNo
    /// and returns from `processCommand`.
    static final int HANDLED     = 2;

    private final AuctionPendingQueue queue;
    private final ClobMatchingEngine matchingEngine;
    private final OrderManager orderManager;
    private final InstrumentStateStore stateStore;
    private final EntryPolicy entryPolicy;
    private final Consumer<ClobMatchingEngine.MutableMatchingEventImpl> eventRouter;
    private final ClobMatchingEngine.MutableMatchingEventImpl scratchEvent;
    private final LongArrayList residualScratch;
    private final ExpireSink residualExpireSink = this::emitExpired;
    /// F-035 T1-6b — invoked from `tryNewOrder` whenever the entry-policy
    /// router returns `REJECT` (defence-in-depth phase rejection). The
    /// callback receives the original command and a short reason string;
    /// the receiver (`InstrumentProcessor`) translates it into a
    /// Micrometer counter increment + WARN log.
    private final BiConsumer<MatchingCommand, String> phaseRejectionRecorder;

    AuctionTifSupport(final AuctionPendingQueue queueArg,
                      final ClobMatchingEngine matchingEngineArg,
                      final OrderManager orderManagerArg,
                      final InstrumentStateStore stateStoreArg,
                      final EntryPolicy entryPolicyArg,
                      final Consumer<ClobMatchingEngine.MutableMatchingEventImpl> eventRouterArg) {
        this(queueArg, matchingEngineArg, orderManagerArg, stateStoreArg, entryPolicyArg,
                eventRouterArg, (cmd, reason) -> { /* no-op recorder */ });
    }

    AuctionTifSupport(final AuctionPendingQueue queueArg,
                      final ClobMatchingEngine matchingEngineArg,
                      final OrderManager orderManagerArg,
                      final InstrumentStateStore stateStoreArg,
                      final EntryPolicy entryPolicyArg,
                      final Consumer<ClobMatchingEngine.MutableMatchingEventImpl> eventRouterArg,
                      final BiConsumer<MatchingCommand, String> phaseRejectionRecorderArg) {
        this.queue = queueArg;
        this.matchingEngine = matchingEngineArg;
        this.orderManager = orderManagerArg;
        this.stateStore = stateStoreArg;
        this.entryPolicy = entryPolicyArg;
        this.eventRouter = eventRouterArg;
        this.scratchEvent = new ClobMatchingEngine.MutableMatchingEventImpl();
        this.residualScratch = new LongArrayList(64, Long.MIN_VALUE);
        this.phaseRejectionRecorder = phaseRejectionRecorderArg;
    }

    AuctionPendingQueue queue() { return queue; }

    /// Routes a NEW_ORDER for an auction-only orderType. Returns a
    /// `NOT_AUCTION` / `BOOK` / `HANDLED` code. See class doc.
    int tryNewOrder(final MatchingCommand command) {
        int ot = command.orderType();
        boolean isAuctionTif = ot == OrderType.MOO.wireValue()
                || ot == OrderType.LOO.wireValue()
                || ot == OrderType.MOC.wireValue()
                || ot == OrderType.LOC.wireValue();
        if (!isAuctionTif) {
            return NOT_AUCTION;
        }
        AuctionPendingQueue.RoutingDecision rd = AuctionPendingQueue.route(
                ot, stateStore.getState(), stateStore.getSubPhase(), entryPolicy);
        if (rd == AuctionPendingQueue.RoutingDecision.REJECT) {
            // F-035 T1-6b — defence-in-depth phase rejection.
            phaseRejectionRecorder.accept(command,
                    "matching-layer entry-policy phase rejection (state="
                            + stateStore.getState() + ", subPhase="
                            + stateStore.getSubPhase() + ", entryPolicy="
                            + entryPolicy + ")");
            emitRejected(command);
            return HANDLED;
        }
        if (rd == AuctionPendingQueue.RoutingDecision.BOOK) {
            return BOOK;
        }
        OrderEntry entry = matchingEngine.orderEntryPool().claim();
        if (entry == null) {
            emitRejected(command);
            return HANDLED;
        }
        entry.orderId(command.orderId())
             .price(command.price())
             .quantity(command.quantity())
             .entryNanos(matchingEngine.clock().nanos())
             .accountId(command.accountId())
             .sessionId(command.sessionId())
             .firmId(command.firmId())
             .displayQty(command.displayQuantity())
             .minQty(command.minQuantity())
             .orderType(ot)
             // F-035 — side is required by the drain path's `inferSide`
             // when no `OrderState` has been registered yet (STAGED
             // routing skips `OrderManager`).
             .side(command.side());
        boolean openingBound = ot == OrderType.MOO.wireValue() || ot == OrderType.LOO.wireValue();
        if (openingBound) {
            queue.addOpening(command.orderId(), entry);
        } else {
            queue.addClosing(command.orderId(), entry);
        }
        emitAccepted(command);
        return HANDLED;
    }

    /// Returns true if `command.orderId()` was found in the queue and a
    /// `Cancelled` event was emitted. Caller should advance seqNo and
    /// return.
    boolean tryCancelFromQueue(final MatchingCommand command) {
        OrderEntry queued = queue.remove(command.orderId());
        if (queued == null) {
            return false;
        }
        matchingEngine.orderEntryPool().release(queued);
        emitCancelledFromQueue(command);
        return true;
    }

    /// Inserts a previously-staged opening-bound order into the order book.
    /// Used as drain sink for `CLOSED -> PRE_OPEN`.
    void insertOpeningIntoBook(final OrderEntry entry) {
        insertStagedOrExpire(entry);
    }

    /// Symmetric drain sink for `CONTINUOUS -> PRE_CLOSE`.
    void insertClosingIntoBook(final OrderEntry entry) {
        insertStagedOrExpire(entry);
    }

    /// Moves a staged auction order into the book, or expires it when the book cannot create
    /// a level at its price (T-0222: the instrument's price-level limit is reached). A staged
    /// order was acknowledged when it was entered, so it ends as Expired, as staged orders
    /// that never reach an auction do.
    private void insertStagedOrExpire(final OrderEntry entry) {
        OrderBook book = inferSide(entry);
        if (book.canRestAt(entry.price())) {
            book.insert(entry);
        } else {
            expireStagedOrder(entry);
        }
    }

    /// Drain sink: emits Expired and releases the entry. Used at `CLOSED`
    /// transitions to flush residual staged orders.
    void expireStagedOrder(final OrderEntry entry) {
        emitExpired(entry.orderId(), entry.sessionId(), entry.quantity());
        matchingEngine.orderEntryPool().release(entry);
    }

    /// Walks both books and expires resting auction-only orders whose
    /// `OrderType.wireValue()` is in `targetTypes` (TD-11). Allocation-free
    /// over the internal scratch buffer.
    void expireResidualAuctionOrders(final Set<OrderType> targetTypes) {
        residualScratch.clear();
        int mooW = OrderType.MOO.wireValue();
        int looW = OrderType.LOO.wireValue();
        int mocW = OrderType.MOC.wireValue();
        int locW = OrderType.LOC.wireValue();
        boolean wantMoo = targetTypes.contains(OrderType.MOO);
        boolean wantLoo = targetTypes.contains(OrderType.LOO);
        boolean wantMoc = targetTypes.contains(OrderType.MOC);
        boolean wantLoc = targetTypes.contains(OrderType.LOC);

        collectResidualIds(matchingEngine.bids(), wantMoo, wantLoo, wantMoc, wantLoc,
                mooW, looW, mocW, locW, residualScratch);
        collectResidualIds(matchingEngine.asks(), wantMoo, wantLoo, wantMoc, wantLoc,
                mooW, looW, mocW, locW, residualScratch);

        for (int i = 0, n = residualScratch.size(); i < n; i++) {
            long orderId = residualScratch.getLong(i);
            OrderEntry removed = matchingEngine.bids().removeById(orderId);
            if (removed == null) {
                removed = matchingEngine.asks().removeById(orderId);
            }
            if (removed == null) {
                continue;
            }
            residualExpireSink.expire(orderId, removed.sessionId(), removed.quantity());
            matchingEngine.orderEntryPool().release(removed);
        }
        residualScratch.clear();
    }

    private static void collectResidualIds(final OrderBook book,
            final boolean wantMoo, final boolean wantLoo, final boolean wantMoc, final boolean wantLoc,
            final int mooW, final int looW, final int mocW, final int locW,
            final LongArrayList sink) {
        book.forEachLevel((key, deque) -> {
            for (final OrderEntry e : deque) {
                int ot = e.orderType();
                boolean match =
                        (wantMoo && ot == mooW) || (wantLoo && ot == looW)
                     || (wantMoc && ot == mocW) || (wantLoc && ot == locW);
                if (match && e.quantity() > 0) {
                    sink.addLong(e.orderId());
                }
            }
        });
    }

    private OrderBook inferSide(final OrderEntry entry) {
        // Prefer the side stored on the entry itself (set by `tryQueue`
        // for STAGED routing where `OrderManager` has not yet seen the
        // order). Fall back to the `OrderState` registered in
        // `OrderManager` for callers that built the entry through the
        // normal book-insert path. The final fallback to `BUY` is the
        // legacy behaviour preserved for pre-F-035 callers.
        int side = entry.side();
        if (side < 0) {
            OrderState st = orderManager.getState(entry.orderId());
            side = (st != null) ? st.side() : Side.BUY.wireValue();
        }
        return (side == Side.BUY.wireValue()) ? matchingEngine.bids() : matchingEngine.asks();
    }

    private void emitRejected(final MatchingCommand command) {
        scratchEvent.reset();
        scratchEvent.eventType(1)
                    .orderId(command.orderId())
                    .sessionId(command.sessionId())
                    .execType(ExecType.REJECTED.wireValue())
                    .fillPrice(0).fillQuantity(0)
                    .leavesQuantity(command.quantity()).cumulativeQuantity(0)
                    .eventSeqNo(0).receiptTimestampNs(0).executionTimestampNs(0)
                    .clOrdId(command.clOrdId());
        eventRouter.accept(scratchEvent);
    }

    private void emitAccepted(final MatchingCommand command) {
        scratchEvent.reset();
        scratchEvent.eventType(1)
                    .orderId(command.orderId())
                    .sessionId(command.sessionId())
                    .execType(ExecType.NEW.wireValue())
                    .fillPrice(0).fillQuantity(0)
                    .leavesQuantity(command.quantity()).cumulativeQuantity(0)
                    .eventSeqNo(0).receiptTimestampNs(0).executionTimestampNs(0)
                    .clOrdId(command.clOrdId());
        eventRouter.accept(scratchEvent);
    }

    private void emitCancelledFromQueue(final MatchingCommand command) {
        scratchEvent.reset();
        scratchEvent.eventType(1)
                    .orderId(command.orderId())
                    .sessionId(command.sessionId())
                    .execType(ExecType.CANCELLED.wireValue())
                    .fillPrice(0).fillQuantity(0)
                    .leavesQuantity(0).cumulativeQuantity(0)
                    .eventSeqNo(0).receiptTimestampNs(0).executionTimestampNs(0)
                    .clOrdId(command.clOrdId());
        eventRouter.accept(scratchEvent);
    }

    void emitExpired(final long orderId, final int sessionId, final long leavesQty) {
        scratchEvent.reset();
        scratchEvent.eventType(1)
                    .orderId(orderId)
                    .sessionId(sessionId)
                    .execType(ExecType.EXPIRED.wireValue())
                    .fillPrice(0).fillQuantity(0)
                    .leavesQuantity(leavesQty).cumulativeQuantity(0)
                    .eventSeqNo(0).receiptTimestampNs(0).executionTimestampNs(0)
                    .clOrdId("");
        eventRouter.accept(scratchEvent);
    }

    /// Functional sink invoked once per residual order; supplies the
    /// `ExecType=Expired` event to the caller's event-routing path.
    @FunctionalInterface
    interface ExpireSink {
        void expire(long orderId, int sessionId, long leavesQty);
    }
}
