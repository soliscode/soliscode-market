/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

import org.agrona.collections.Int2ObjectHashMap;
import org.agrona.collections.Long2ObjectHashMap;
import org.agrona.collections.LongArrayList;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.RefusalReason;
import com.soliscode.market.api.Side;
import com.soliscode.market.api.features.ExecInstFlags;

/// Maintains order lifecycle state and orchestrates matching. Owns the `OrderStatePool`
/// and three session/firm/account-to-order indexes.
///
/// Thread safety: NOT thread-safe. Single-threaded access guaranteed by the
/// owning `InstrumentProcessor`.
public final class OrderManager {

    /// Sentinel value: cancel all sessions (POST_CLOSE wind-down).
    static final int ALL_SESSIONS_SENTINEL = -1;

    private static final Logger LOG = LoggerFactory.getLogger(OrderManager.class);

    // orderId -> OrderState
    private final Long2ObjectHashMap<OrderState> orderStates;
    // T-0062 / ADR 023: bucket key is `command.participantId()` when set
    // (production path with `ParticipantIdAllocator` wired) and falls
    // back to `command.sessionId()` when participantId is the sentinel
    // 0 (legacy / Topology A / unit tests). The key is consistent
    // between add and remove because `OrderState.participantId()` is
    // captured at NewOrder time and re-used at Cancel time.
    private final Int2ObjectHashMap<LongArrayList> sessionOrders;
    // firmId -> [orderId]
    private final Int2ObjectHashMap<LongArrayList> firmOrders;
    // accountId -> [orderId]
    private final Int2ObjectHashMap<LongArrayList> accountOrders;

    private final OrderStatePool statePool;
    private final StopList stopList;

    // Pre-allocated event for emitting New/Cancelled/Rejected events
    private final ClobMatchingEngine.MutableMatchingEventImpl syntheticEvent;

    // Pre-allocated result list for per-call events
    private final List<MatchingEvent> localResults = new ArrayList<>(32);

    /// T-0142 — pre-allocated, reset-in-place pool backing the four
    /// `emit*` event builders (mirrors `ClobMatchingEngine`'s result
    /// pool). Sized to `maxOrders` at construction: the largest event
    /// batch one command can produce is a cancel-all emitting one
    /// CANCELLED per live order, and live orders are bounded by
    /// `maxOrders`. Entries are reused in place each `process()` call;
    /// growth past the pre-sized capacity allocates on the matching
    /// thread and is surfaced via WARN + [#eventPoolGrowth()].
    private final List<ClobMatchingEngine.MutableMatchingEventImpl> eventPool;
    private int eventPoolUsed;
    private long eventPoolGrowth;

    /// T-0044 — All-Or-None resting facility.
    /// Orders carrying `ExecInst='G'` that cannot fully fill on submission and
    /// are not IOC/FOK rest here off-ladder (not in the displayed book) and
    /// are re-evaluated on every contra-side book change. FIFO time priority
    /// within the facility; `aonFifo` preserves submission order.
    private final Long2ObjectHashMap<OrderState> restingAonByOrderId =
            new Long2ObjectHashMap<>(64, 0.6f);
    private final LongArrayList aonFifo = new LongArrayList();

    /// T-0229: see [#lastAuctionFillCumQty].
    private long lastAuctionFillCumQty;

    /// Creates an order manager.
    ///
    /// @param maxOrders maximum number of concurrent live orders
    /// @param statePoolArg pre-allocated pool of `OrderState` instances
    /// @param stopListArg the stop list for this instrument
    public OrderManager(final int maxOrders, final OrderStatePool statePoolArg, final StopList stopListArg) {
        this.orderStates    = new Long2ObjectHashMap<>(maxOrders * 2, 0.6f);
        this.sessionOrders  = new Int2ObjectHashMap<>(64, 0.6f);
        this.firmOrders     = new Int2ObjectHashMap<>(64, 0.6f);
        this.accountOrders  = new Int2ObjectHashMap<>(64, 0.6f);
        this.statePool      = statePoolArg;
        this.stopList       = stopListArg;
        this.syntheticEvent = new ClobMatchingEngine.MutableMatchingEventImpl();
        this.eventPool      = new ArrayList<>(maxOrders);
        for (int i = 0; i < maxOrders; i++) {
            eventPool.add(new ClobMatchingEngine.MutableMatchingEventImpl());
        }
    }

    // -------------------------------------------------------------------------
    // Main command dispatch
    // -------------------------------------------------------------------------

    /// Processes a command through the order lifecycle.
    ///
    /// @param command the matching command
    /// @param engine the CLOB engine for this instrument
    ///
    /// @return list of resulting events
    public List<MatchingEvent> process(final MatchingCommand command, final ClobMatchingEngine engine) {
        localResults.clear();
        // T-0142: rewind the event pool — entries are reused in place each
        // command, mirroring the engine's result-pool contract.
        eventPoolUsed = 0;

        switch (command.commandType()) {
            case 1 -> processNewOrder(command, engine, localResults);          // NEW_ORDER
            case 2 -> processCancel(command, engine, localResults);            // CANCEL
            case 3 -> processCancelReplace(command, engine, localResults);     // CANCEL_REPLACE
            case 4 -> processCancelAll(indexKey(command), engine); // CANCEL_ALL
            default -> {
                // any other command type changes no order
            }
        }

        return localResults;
    }

    /// T-0062 / ADR 023: returns the bucket key for the per-participant
    /// `sessionOrders` index. Production commands carry a non-zero
    /// `participantId` from `ParticipantIdAllocator`; legacy / test
    /// commands carry `participantId=0` and fall back to `sessionId`.
    private static int indexKey(final MatchingCommand command) {
        int pid = command.participantId();
        return pid != 0 ? pid : command.sessionId();
    }

    /// T-0062 / ADR 023: returns the bucket key for an `OrderState`
    /// captured at NewOrder time. Mirrors [`indexKey(MatchingCommand)`]
    /// so add and remove always use the same key.
    private static int indexKey(final OrderState state) {
        int pid = state.participantId();
        return pid != 0 ? pid : state.sessionId();
    }

    // -------------------------------------------------------------------------
    // Kill-switch operations
    // -------------------------------------------------------------------------

    /// Cancels all orders for the given session.
    ///
    /// @param sessionId the session to cancel
    /// @param eventSink receives each cancelled event
    /// @param engine the CLOB engine for book removal
    public void cancelAllForSession(final int sessionId, final Consumer<MatchingEvent> eventSink,
                                    final ClobMatchingEngine engine) {
        LongArrayList orderIds = sessionOrders.get(sessionId);
        if (orderIds == null || orderIds.isEmpty()) {
            return;
        }

        // Iterate a copy since removal modifies the list
        long[] ids = orderIds.toLongArray();
        for (final long orderId : ids) {
            cancelOrder(orderId, engine, eventSink);
        }
    }

    /// Cancels all orders for the given firm across all sessions.
    ///
    /// @param firmId the firm to cancel
    /// @param eventSink receives each cancelled event
    /// @param engine the CLOB engine for book removal
    public void cancelAllForFirm(final int firmId, final Consumer<MatchingEvent> eventSink,
                                 final ClobMatchingEngine engine) {
        LongArrayList orderIds = firmOrders.get(firmId);
        if (orderIds == null || orderIds.isEmpty()) {
            return;
        }

        long[] ids = orderIds.toLongArray();
        for (final long orderId : ids) {
            cancelOrder(orderId, engine, eventSink);
        }
    }

    /// Cancels all orders for the given account across all sessions.
    ///
    /// @param accountId the account to cancel
    /// @param eventSink receives each cancelled event
    /// @param engine the CLOB engine for book removal
    public void cancelAllForAccount(final int accountId, final Consumer<MatchingEvent> eventSink,
                                    final ClobMatchingEngine engine) {
        LongArrayList orderIds = accountOrders.get(accountId);
        if (orderIds == null || orderIds.isEmpty()) {
            return;
        }

        long[] ids = orderIds.toLongArray();
        for (final long orderId : ids) {
            cancelOrder(orderId, engine, eventSink);
        }
    }

    // -------------------------------------------------------------------------
    // Time-in-force bulk cancel (Feature 029)
    // -------------------------------------------------------------------------

    /// Cancels all live orders whose time-in-force matches the given wire value.
    /// Used by CANCEL_ALL_DAY to cancel all DAY orders while preserving GTC/GTD.
    ///
    /// @param targetTif the time-in-force wire value to match (e.g. 0 for DAY)
    /// @param eventSink receives each cancelled event
    /// @param engine the CLOB engine for book removal
    public void cancelAllByTimeInForce(final int targetTif,
                                       final Consumer<MatchingEvent> eventSink,
                                       final ClobMatchingEngine engine) {
        // Snapshot keys to avoid ConcurrentModificationException during removal
        Long[] keys = orderStates.keySet().toArray(new Long[0]);
        for (final Long orderId : keys) {
            OrderState state = orderStates.get(orderId);
            if (state != null && state.timeInForce() == targetTif) {
                cancelOrder(orderId, engine, eventSink);
            }
        }
    }

    // -------------------------------------------------------------------------
    // OrderState accessors
    // -------------------------------------------------------------------------

    /// Returns the `OrderState` for the given orderId, or `null`.
    ///
    /// @param orderId the order ID to look up
    /// @return the order state, or `null` if not found
    public OrderState getState(final long orderId) {
        return orderStates.get(orderId);
    }

    /// Returns the number of live orders.
    ///
    /// @return live order count
    public int liveOrderCount() {
        return orderStates.size();
    }

    // -------------------------------------------------------------------------
    // Internal processing
    // -------------------------------------------------------------------------

    private void processNewOrder(final MatchingCommand command, final ClobMatchingEngine engine,
                                 final List<MatchingEvent> results) {
        int orderType = command.orderType();

        // Re-use an existing OrderState if this orderId is already tracked. This
        // happens when InstrumentProcessor re-submits a stop order via a synthetic
        // NEW_ORDER after trigger — the OrderState was created on the original
        // submission and must be updated in place, not replaced.
        OrderState existing = orderStates.get(command.orderId());
        boolean isResubmit = existing != null;

        if (turnedAwayForCapacity(command, engine, existing, results)) {
            return;
        }

        OrderState state = existing != null ? existing : statePool.claim();
        if (state == null) {
            // Pool exhausted — emit rejected event
            emitRejected(command.orderId(), command.sessionId(), command.quantity(), RefusalReason.ORDER_CAPACITY,
                    results);
            return;
        }
        initState(state, command, orderType);

        // Register in state map and indexes (only on first submission)
        if (!isResubmit) {
            // T-0606: a triggered stop's synthetic command has no ClOrdID; the entered order's is kept.
            state.identityFrom(command);
            register(state, command);
        }

        // Stop/StopLimit: add to stop list, do not submit to engine
        if (orderType == OrderType.STOP.wireValue()
                || orderType == OrderType.STOP_LIMIT.wireValue()) {
            restStopOrder(command, engine, state, orderType, results);
            return;
        }

        if (cancelledOrHeldBeforeMatching(command, engine, state, orderType, results)) {
            return;
        }

        // Emit ExecType=New before matching (acknowledgement)
        emitNew(command.orderId(), command.sessionId(), command.quantity(), results);

        // Submit to engine for matching (counted form — allocation-free, T-0142)
        int engineEventCount = engine.submitCounted(command);
        mergeAndUpdateState(state, engine, engineEventCount, results);

        // IOC residual cancellation
        if (orderType == OrderType.IOC.wireValue()
                && state.leavesQty() > 0
                && state.status() == OrderState.WORKING) {
            cancelOrderFromBook(command.orderId(), state, engine, results);
        }
    }

    /// T-0222: an order the book has no room for is turned away before anything is created for it
    /// (F-001 AC-CLOB-26). A triggered stop order (one already tracked) was acknowledged when it was
    /// entered, so it ends as a cancellation, not a rejection.
    ///
    /// @return whether the order was turned away
    private boolean turnedAwayForCapacity(final MatchingCommand command, final ClobMatchingEngine engine,
            final @Nullable OrderState existing, final List<MatchingEvent> results) {
        RefusalReason noRoom = capacityRefusal(command, engine);
        if (noRoom == RefusalReason.NONE) {
            return false;
        }
        if (existing != null) {
            releaseState(existing);
            emitCancelledEvent(command.orderId(), command.sessionId(), 0, 0, noRoom, results);
        } else {
            emitRejected(command.orderId(), command.sessionId(), command.quantity(), noRoom, results);
        }
        return true;
    }

    /// Adds a new order to the state map and to the session, firm and account indexes.
    private void register(final OrderState state, final MatchingCommand command) {
        orderStates.put(command.orderId(), state);
        addToIndex(sessionOrders, indexKey(command), command.orderId());
        if (command.firmId() != 0) {
            addToIndex(firmOrders, command.firmId(), command.orderId());
        }
        if (command.accountId() != 0) {
            addToIndex(accountOrders, command.accountId(), command.orderId());
        }
    }

    /// Initialises a new order's state from its command (an iceberg's display and hidden
    /// quantities too, Feature 023).
    private static void initState(final OrderState state, final MatchingCommand command, final int orderType) {
        state.orderId(command.orderId())
             .sessionId(command.sessionId())
             .side(command.side())
             .orderType(orderType)
             .timeInForce(command.timeInForce())
             .price(command.price())
             .leavesQty(command.quantity())
             .cumQty(0)
             .status(OrderState.WORKING)
             .firmId(command.firmId())
             .accountId(command.accountId())
             .participantId(command.participantId());

        // Iceberg setup (Feature 023)
        if (command.displayQuantity() > 0) {
            state.displayQty(command.displayQuantity())
                    .hiddenQty(command.quantity() - command.displayQuantity());
        }
    }

    /// Rests a stop or stop-limit order in the stop list and acknowledges it, or rejects it when
    /// the stop list has no room (no entry left, or no room at its stop price).
    private void restStopOrder(final MatchingCommand command, final ClobMatchingEngine engine,
                               final OrderState state, final int orderType, final List<MatchingEvent> results) {
        StopEntry stopEntry = stopList.canAdd(command.side(), command.stopPrice()) ? stopList.claim() : null;
        if (stopEntry == null) {
            // Pool exhausted — clean up and reject
            unregister(state, command.orderId());
            statePool.release(state);
            emitRejected(command.orderId(), command.sessionId(), command.quantity(),
                    stopList.canAdd(command.side(), command.stopPrice())
                            ? RefusalReason.ORDER_CAPACITY : RefusalReason.PRICE_LEVEL_LIMIT, results);
            return;
        }
        stopEntry.orderId(command.orderId())
                 .stopPrice(command.stopPrice())
                 .orderType(orderType)
                 .limitPrice(command.price())
                 .side(command.side())
                 .quantity(command.quantity())
                 .accountId(command.accountId())
                 .firmId(command.firmId())
                 .sessionId(command.sessionId())
                 .state(StopEntry.RESTING)
                 .entryNanos(engine.clock().nanos())
                 .displayQty(command.displayQuantity())
                 .minQty(command.minQuantity());
        stopList.add(stopEntry);
        // Emit ExecType=New for the stop order ack
        emitNew(command.orderId(), command.sessionId(), command.quantity(), results);
    }

    /// The fill-or-kill and all-or-none checks before an order is matched. A FOK order the book
    /// cannot fill in full is cancelled with no New ack. T-0044: an AON order the book cannot fill
    /// in full in one sweep is cancelled outright if it is IOC or MARKET (mirroring the FOK
    /// pre-check); a DAY/GTC/GTD one rests off-ladder in the AON facility and is re-evaluated on
    /// every contra-side book change.
    ///
    /// @return whether the order was cancelled or put in the AON facility (it is then not matched)
    private boolean cancelledOrHeldBeforeMatching(final MatchingCommand command, final ClobMatchingEngine engine,
            final OrderState state, final int orderType, final List<MatchingEvent> results) {
        boolean fok = orderType == OrderType.FOK.wireValue();
        boolean aon = (command.execInstFlags() & ExecInstFlags.AON) != 0;
        if (!fok && !aon) {
            return false;
        }
        // FOK: dry-run check before emitting New ack
        if (engine.computeFillableQty(command) >= command.quantity()) {
            return false;
        }
        if (fok || orderType == OrderType.IOC.wireValue() || orderType == OrderType.MARKET.wireValue()) {
            // Insufficient liquidity — cancel immediately, no fills, no New ack
            unregister(state, command.orderId());
            state.status(OrderState.CANCELLED);
            statePool.release(state);
            emitCancelledEvent(command.orderId(), command.sessionId(), 0, 0, results);
            return true;
        }
        // DAY / GTC / GTD — park off-ladder. Emit only the New ack.
        state.aonResting(true);
        restingAonByOrderId.put(command.orderId(), state);
        aonFifo.addLong(command.orderId());
        emitNew(command.orderId(), command.sessionId(), command.quantity(), results);
        return true;
    }

    private void processCancel(final MatchingCommand command, final ClobMatchingEngine engine,
                               final List<MatchingEvent> results) {
        OrderState state = orderStates.get(command.orderId());
        if (state == null) {
            // T-0219: the order is no longer open here (filled, cancelled, expired or never
            // accepted). Say so, so the request is answered instead of vanishing.
            emitRefusedEvent(command, RefusalReason.ORDER_NOT_OPEN, results);
            return;
        }

        cancelOrderFromBook(command.orderId(), state, engine, results);
    }

    private void processCancelReplace(final MatchingCommand command, final ClobMatchingEngine engine,
                                      final List<MatchingEvent> results) {
        OrderState state = orderStates.get(command.orderId());
        if (state == null) {
            // T-0219: no longer open here; the replace arrived too late.
            emitRefusedEvent(command, RefusalReason.ORDER_NOT_OPEN, results);
            return;
        }

        // T-0219 — refuse, before anything changes, a replace the order cannot take.
        RefusalReason refusal = replaceRefusal(command, state, engine);
        if (refusal != RefusalReason.NONE) {
            emitRefusedEvent(command, refusal, results);
            return;
        }

        // T-0044 — Release any AON-resting state before the standard replace path
        // touches the book. The replacement is re-evaluated through `engine.submit`
        // below; if the new command still carries AON it will fall through this
        // priority-preserving path (book-resident-only) and pick up AON semantics
        // on the next inbound command via a fresh new-order submission.
        if (state.aonResting()) {
            removeFromAonFacility(command.orderId());
            state.aonResting(false);
        }

        // T-0606: the replace's own ClOrdID and ExecInst flags are the order's from now on, on every path.
        state.identityFrom(command);

        long newLeavesQty = command.quantity() - state.cumQty();

        // Priority-preserving path: same price, same order type, quantity unchanged
        // or decreased. Update the resting order quantity in place so its queue
        // position is retained.
        if (newLeavesQty > 0
                && command.price() == state.price()
                && command.orderType() == state.orderType()
                && newLeavesQty <= state.leavesQty()) {
            OrderBook book = state.side() == Side.BUY.wireValue() ? engine.bids() : engine.asks();
            if (book.updateQuantityInPlace(command.orderId(), state.price(), newLeavesQty)) {
                state.leavesQty(newLeavesQty);
                emitReplaceEvent(command.orderId(), state.sessionId(), newLeavesQty, state.cumQty(), results);
                return;
            }
        }

        // Remove old order from book using the old (current) resting price
        OrderEntry removed = null;
        if (state.side() == Side.BUY.wireValue()) {
            removed = engine.bids().remove(command.orderId(), state.price());
        } else {
            removed = engine.asks().remove(command.orderId(), state.price());
        }
        if (removed != null) {
            engine.orderEntryPool().release(removed);
        }

        // Update state — preserve cumQty from prior fills, track new price/type
        state.leavesQty(Math.max(0, newLeavesQty))
                .orderType(command.orderType())
                .price(command.price());

        // Re-submit to engine (counted form — allocation-free, T-0142)
        int engineEventCount = engine.submitCounted(command);
        mergeAndUpdateState(state, engine, engineEventCount, results);
    }

    /// T-0539: each cancelled order's report is copied into a pooled event before it is kept.
    /// `cancelOrder` fills one reused event for every order, so keeping that event itself made
    /// the command's results the last order's report, once for each order.
    private void processCancelAll(final int sessionId, final ClobMatchingEngine engine) {
        if (sessionId == ALL_SESSIONS_SENTINEL) {
            // Cancel everything — copy keys to avoid ConcurrentModificationException
            Long[] keys = orderStates.keySet().toArray(new Long[0]);
            for (final Long orderId : keys) {
                cancelOrder(orderId, engine, this::keepCopy);
            }
        } else {
            cancelAllForSession(sessionId, this::keepCopy, engine);
        }
    }

    /// T-0539: keeps a copy of an event in this command's results.
    private void keepCopy(final MatchingEvent event) {
        localResults.add(copyToPool(event));
    }

    void cancelOrder(final long orderId, final ClobMatchingEngine engine, final Consumer<MatchingEvent> eventSink) {
        OrderState state = orderStates.get(orderId);
        if (state == null) {
            return;
        }
        cancelOrderFromBook(orderId, state, engine, null);
        // Emit via eventSink
        syntheticEvent.reset();
        syntheticEvent.eventType(1)
                      .orderId(orderId)
                      .sessionId(state.sessionId())
                      .execType(ExecType.CANCELLED.wireValue())
                      .fillPrice(0)
                      .fillQuantity(0)
                      .leavesQuantity(0)
                      .cumulativeQuantity(state.cumQty())
                      .eventSeqNo(0)
                      .receiptTimestampNs(0)
                      .executionTimestampNs(0)
                      .clOrdId("");
        eventSink.accept(syntheticEvent);
    }

    private void cancelOrderFromBook(final long orderId, final OrderState state, final ClobMatchingEngine engine,
                                     final @Nullable List<MatchingEvent> results) {
        // T-0044 — AON resting orders never enter the book. Remove from the
        // AON facility (FIFO list + map) instead of attempting book / stop-list
        // removal so the standard cancel path remains unchanged for normal orders.
        if (state.aonResting()) {
            removeFromAonFacility(orderId);
            state.aonResting(false);
        } else {
            // Remove from book or stop list
            OrderBook book = state.side() == Side.BUY.wireValue() ? engine.bids() : engine.asks();
            OrderEntry removed = book.remove(orderId, state.price());
            if (removed != null) {
                engine.orderEntryPool().release(removed);
            } else {
                // Try stop list
                stopList.remove(orderId);
            }
        }

        // Remove from state map and indexes
        unregister(state, orderId);

        state.status(OrderState.CANCELLED);
        statePool.release(state);

        if (results != null) {
            // Per FIX 4.4: LeavesQty=0 on cancel (nothing remains open)
            emitCancelledEvent(orderId, state.sessionId(), 0, state.cumQty(), results);
        }
    }

    /// Merges the engine's result events into `results`, updating aggressor
    /// and passive `OrderState`s along the way.
    ///
    /// T-0147 ownership contract: engine result entries live in a
    /// reset-in-place pool that the **next** `submit` overwrites, so every
    /// event added to `results` here is first **copied** into an
    /// `OrderManager`-pooled entry. Everything `process()` (and the AON
    /// re-evaluation pass) returns is therefore owned by this class and
    /// stable until the next `process()` call — engine entries never escape
    /// this method. Multi-submit passes (AON re-evaluation submits once per
    /// fillable order) depend on this.
    private void mergeAndUpdateState(final OrderState state, final ClobMatchingEngine engine,
                                     final int engineEventCount, final List<MatchingEvent> results) {
        boolean aggressorReleased = false;
        // Indexed read-back via engine.resultAt — no list view, no iterator
        // (T-0142 zero-allocation contract for the steady-state hot path).
        for (int i = 0; i < engineEventCount; i++) {
            MatchingEvent event = engine.resultAt(i);
            ClobMatchingEngine.MutableMatchingEventImpl copy = copyToPool(event);
            boolean own = event.orderId() == state.orderId();
            if (isFill(event.execType())) {
                // T-0606: stamped before either order's state can be released below.
                stampFill(copy, own ? (aggressorReleased ? null : state) : orderStates.get(event.orderId()),
                        engine.clock());
            }
            if (own) {
                if (aggressorReleased) {
                    // State already released by an earlier terminal event in this batch.
                    results.add(copy);
                    continue;
                }
                // Update the aggressor's state from engine events
                if (event.execType() != ExecType.CANCELLED.wireValue()) {
                    state.leavesQty(event.leavesQuantity())
                            .cumQty(event.cumulativeQuantity());
                }
                boolean fullyFilled = event.leavesQuantity()
                        == 0
                        && (event.execType() == ExecType.FILL.wireValue()
                                || event.execType() == ExecType.PARTIAL_FILL.wireValue());
                boolean cancelledMidSweep =
                        event.execType() == ExecType.CANCELLED.wireValue();
                if (fullyFilled || cancelledMidSweep) {
                    // Remove from indexes
                    releaseWithStatus(state, state.orderId(),
                            fullyFilled ? OrderState.FILLED : OrderState.CANCELLED);
                    aggressorReleased = true;
                }
            } else {
                updatePassiveState(event);
            }
            results.add(copy);
        }
    }

    private static boolean isFill(final int execType) {
        return execType == ExecType.FILL.wireValue() || execType == ExecType.PARTIAL_FILL.wireValue();
    }

    /// T-0606 (ADR 064, section 1): a fill carries its order's `ClOrdID`, `ExecInst` flags and firm, and the
    /// time it was made (epoch nanoseconds: on a cluster the log entry's time, the same on every member).
    ///
    /// @param fill the pooled copy of the fill
    /// @param order the order's state, or `null` when it is not known here
    /// @param clock the engine's clock
    static void stampFill(final ClobMatchingEngine.MutableMatchingEventImpl fill, final @Nullable OrderState order,
            final MatchingClock clock) {
        fill.executionTimestampNs(clock.epochNanos());
        if (order != null) {
            fill.order(order.clOrdIdBytes(), order.clOrdIdLength(), order.execInstFlags(), order.firmId());
        }
    }

    /// Passive (resting) side of an engine event: updates its OrderState so subsequent
    /// lifecycle operations (cancel/replace) see the correct cumQty. The engine emits
    /// resting-side fill events with cumulativeQuantity=0, so fillQuantity is accumulated into
    /// the existing state instead of overwriting it. Fully-filled resting orders are released,
    /// and so are resting orders the engine cancelled (e.g., SMP CANCEL_RESTING / CANCEL_BOTH),
    /// so they stop appearing in cancel-all targets and the live order count.
    private void updatePassiveState(final MatchingEvent event) {
        int passiveExec = event.execType();
        boolean fill = passiveExec == ExecType.FILL.wireValue()
                || passiveExec == ExecType.PARTIAL_FILL.wireValue();
        if (!fill && passiveExec != ExecType.CANCELLED.wireValue()) {
            return;
        }
        OrderState passiveState = orderStates.get(event.orderId());
        if (passiveState == null) {
            return;
        }
        if (!fill) {
            releaseWithStatus(passiveState, event.orderId(), OrderState.CANCELLED);
            return;
        }
        passiveState.cumQty(passiveState.cumQty() + event.fillQuantity())
                    .leavesQty(event.leavesQuantity());
        if (event.leavesQuantity() == 0) {
            releaseWithStatus(passiveState, event.orderId(), OrderState.FILLED);
        }
    }

    /// Detaches an engine result event by copying it into an
    /// `OrderManager`-pooled entry (T-0147; see `mergeAndUpdateState` doc).
    private ClobMatchingEngine.MutableMatchingEventImpl copyToPool(final MatchingEvent engineEvent) {
        ClobMatchingEngine.MutableMatchingEventImpl copy = claimEvent();
        copy.copyFrom(engineEvent);
        return copy;
    }

    // -------------------------------------------------------------------------
    // Index management
    // -------------------------------------------------------------------------

    /// Adds an orderId to a per-key index bucket.
    ///
    /// T-0142 allocation note: bucket creation (first order ever seen for
    /// a sessionId/firmId/accountId) and internal `LongArrayList` array
    /// doubling are **warm-up-only** allocations. The key space is the
    /// venue's participant population (bounded, small) and buckets are
    /// never shrunk — `removeFromIndex` swap-removes in place — so each
    /// bucket reaches its high-water capacity once and steady-state
    /// processing performs no allocation here.
    private void addToIndex(final Int2ObjectHashMap<LongArrayList> index, final int key, final long orderId) {
        LongArrayList list = index.get(key);
        if (list == null) {
            list = new LongArrayList();
            index.put(key, list);
        }
        list.addLong(orderId);
    }

    private void removeFromIndex(final Int2ObjectHashMap<LongArrayList> index, final int key, final long orderId) {
        LongArrayList list = index.get(key);
        if (list == null) {
            return;
        }
        int idx = list.indexOf(orderId);
        if (idx >= 0) {
            // Swap with last to avoid O(N) shift
            int last = list.size() - 1;
            if (idx < last) {
                list.setLong(idx, list.getLong(last));
            }
            list.removeAt(last);
        }
    }

    // -------------------------------------------------------------------------
    // Event builders
    // -------------------------------------------------------------------------

    /// Claims the next pre-allocated event from the pool, growing (with a
    /// surfaced WARN) only if a single command emits more events than the
    /// pre-sized capacity (T-0142).
    private ClobMatchingEngine.MutableMatchingEventImpl claimEvent() {
        if (eventPoolUsed < eventPool.size()) {
            ClobMatchingEngine.MutableMatchingEventImpl event = eventPool.get(eventPoolUsed++);
            event.reset();
            return event;
        }
        eventPoolGrowth++;
        if (eventPoolGrowth == 1 || eventPoolGrowth % 64 == 0) {
            LOG.warn("OrderManager event pool grew past its pre-sized capacity "
                    + "({} entries, growth #{}). Increase the order-state pool size "
                    + "(market.matching.order-state-pool-size) that bounds it.",
                    eventPool.size(), eventPoolGrowth);
        }
        ClobMatchingEngine.MutableMatchingEventImpl event =
                new ClobMatchingEngine.MutableMatchingEventImpl();
        eventPool.add(event);
        eventPoolUsed++;
        return event;
    }

    /// Returns how many times the event pool grew past its pre-sized
    /// capacity (T-0142). Non-zero means the matching thread allocated.
    ///
    /// @return the growth count
    public long eventPoolGrowth() {
        return eventPoolGrowth;
    }

    private void emitNew(final long orderId, final int sessionId, final long quantity,
                         final List<MatchingEvent> results) {
        ClobMatchingEngine.MutableMatchingEventImpl event = claimEvent();
        event.eventType(1).orderId(orderId).sessionId(sessionId).execType(ExecType.NEW.wireValue())
             .fillPrice(0).fillQuantity(0).leavesQuantity(quantity).cumulativeQuantity(0)
             .eventSeqNo(0).receiptTimestampNs(0).executionTimestampNs(0).clOrdId("");
        results.add(event);
    }

    /// T-0222 — Returns why the book has no room for a new order that will have to rest, or
    /// [RefusalReason#NONE]. Only an order that cannot trade at all on entry is turned away
    /// here: nothing it does can free a level. One that can trade goes ahead: its fills may
    /// free a level, and if they do not, the engine cancels the remainder with the reason.
    /// Order types that never rest in the book (market, IOC, FOK, stops, and All-Or-None
    /// orders, which fill whole or wait off the ladder) are not affected by the limit.
    private static RefusalReason capacityRefusal(final MatchingCommand command, final ClobMatchingEngine engine) {
        int orderType = command.orderType();
        boolean rests = orderType == OrderType.LIMIT.wireValue()
                || orderType == OrderType.LOO.wireValue() || orderType == OrderType.LOC.wireValue()
                || orderType == OrderType.MOO.wireValue() || orderType == OrderType.MOC.wireValue();
        if (!rests || (command.execInstFlags() & ExecInstFlags.AON) != 0) {
            return RefusalReason.NONE;
        }
        RefusalReason refusal = engine.restRefusal(command.side(), command.price());
        if (refusal == RefusalReason.NONE) {
            return RefusalReason.NONE;
        }
        boolean canTrade = engine.isMatchingEnabled() && engine.computeFillableQty(command) > 0;
        return canTrade ? RefusalReason.NONE : refusal;
    }

    /// Removes an order's state and index entries and returns the state to the pool.
    private void releaseState(final OrderState state) {
        unregister(state, state.orderId());
        state.status(OrderState.CANCELLED);
        statePool.release(state);
    }

    /// Removes an order from the state map and from the session, firm and account indexes it was
    /// added to (by the keys its state holds, the same ones its command was indexed by).
    private void unregister(final OrderState state, final long orderId) {
        orderStates.remove(orderId);
        removeFromIndex(sessionOrders, indexKey(state), orderId);
        if (state.firmId() != 0) {
            removeFromIndex(firmOrders, state.firmId(), orderId);
        }
        if (state.accountId() != 0) {
            removeFromIndex(accountOrders, state.accountId(), orderId);
        }
    }

    /// Reports a new order the venue turned away, with the reason (T-0222). Not a request
    /// refusal: the refused command type stays 0, so the event ends the order.
    private void emitRejected(final long orderId, final int sessionId, final long quantity,
                              final RefusalReason reason, final List<MatchingEvent> results) {
        ClobMatchingEngine.MutableMatchingEventImpl event = claimEvent();
        event.eventType(1).orderId(orderId).sessionId(sessionId).execType(ExecType.REJECTED.wireValue())
             .fillPrice(0).fillQuantity(0).leavesQuantity(quantity).cumulativeQuantity(0)
             .eventSeqNo(0).receiptTimestampNs(0).executionTimestampNs(0).clOrdId("")
             .refusal(0, reason.wireValue());
        results.add(event);
    }

    /// T-0229 — applies one auction fill to an order: its book entry and its `OrderState`.
    ///
    /// An auction fill is a trade like any other. The entry's quantity is reduced where it
    /// stands, so an order filled in part keeps its place in the queue; an entry filled in full
    /// leaves the book and returns to the pool, or, for an iceberg with hidden quantity left,
    /// is refilled with the next clip at the back of its level, as in continuous matching. The
    /// state's cumulative quantity grows by the fill and its leaves quantity becomes what the
    /// order has in the book; an order with nothing left there is released, so it no longer
    /// counts as live and a later cancel finds no order.
    ///
    /// (Before T-0229 an auction changed only the book. A fully filled order stayed open in
    /// this manager and could still be cancelled, and every auction fill was reported as a
    /// complete fill.)
    ///
    /// @param orderId the filled order
    /// @param fillQty the quantity filled
    /// @param book the side of the book the order rests on
    /// @param entryPool the pool a fully filled entry returns to
    /// @param nowNanos the time an iceberg refill re-enters the book at (ADR 041, [MatchingClock])
    /// @return the order's open quantity after the fill; [#lastAuctionFillCumQty] gives its
    ///         cumulative quantity
    long applyAuctionFill(final long orderId, final long fillQty, final OrderBook book,
            final OrderEntryPool entryPool, final long nowNanos) {
        OrderState state = orderStates.get(orderId);
        OrderEntry entry = book.findById(orderId);
        long resting = 0L;
        if (entry != null) {
            resting = Math.max(0L, entry.quantity() - fillQty);
            if (resting > 0) {
                entry.quantity(resting);
            } else {
                book.removeById(orderId);
                if (state != null && state.isIceberg() && state.hiddenQty() > 0) {
                    resting = Math.min(state.displayQty(), state.hiddenQty());
                    state.hiddenQty(state.hiddenQty() - resting);
                    entry.quantity(resting);
                    entry.entryNanos(nowNanos);
                    book.insert(entry);
                } else if (state != null) {
                    entryPool.release(entry);
                }
            }
        }
        if (state == null) {
            // An entry this manager does not track (none in production; it did not come from
            // the pool, so it is not returned to it): report it by itself.
            lastAuctionFillCumQty = fillQty;
            return resting;
        }
        // As in continuous matching, the leaves quantity is what the order has in the book.
        state.cumQty(state.cumQty() + fillQty).leavesQty(resting);
        lastAuctionFillCumQty = state.cumQty();
        if (resting == 0) {
            releaseWithStatus(state, orderId, OrderState.FILLED);
        }
        return resting;
    }

    /// The cumulative quantity of the order the last [#applyAuctionFill] call filled.
    ///
    /// @return the cumulative quantity
    long lastAuctionFillCumQty() {
        return lastAuctionFillCumQty;
    }

    /// Ends an order with a terminal status: unregisters it and returns its state to the pool.
    private void releaseWithStatus(final OrderState state, final long orderId, final int terminalStatus) {
        state.status(terminalStatus);
        unregister(state, orderId);
        statePool.release(state);
    }

    /// T-0219 — Why a cancel/replace cannot be applied to an open order, or
    /// [RefusalReason#NONE]: it would change the order's type class, leave no quantity above
    /// what has filled, or need a price level the book cannot create.
    private static RefusalReason replaceRefusal(final MatchingCommand command, final OrderState state,
                                                final ClobMatchingEngine engine) {
        if (OrderType.reportedClass(command.orderType()) != OrderType.reportedClass(state.orderType())) {
            return RefusalReason.ORDER_TYPE_CHANGE;
        }
        if (command.quantity() <= state.cumQty()) {
            return RefusalReason.QUANTITY_NOT_ABOVE_FILLED;
        }
        if (command.price() != state.price()) {
            OrderBook book = state.side() == Side.BUY.wireValue() ? engine.bids() : engine.asks();
            if (!book.canMoveLevel(state.price(), command.price())) {
                return RefusalReason.PRICE_LEVEL_LIMIT;
            }
        }
        return RefusalReason.NONE;
    }

    /// T-0219 — Reports a refused cancel or cancel/replace: `REJECTED` with the refused
    /// request's type and the reason. Nothing about the order changed.
    private void emitRefusedEvent(final MatchingCommand command, final RefusalReason reason,
                                  final List<MatchingEvent> results) {
        ClobMatchingEngine.MutableMatchingEventImpl event = claimEvent();
        event.eventType(1).orderId(command.orderId()).sessionId(command.sessionId())
             .execType(ExecType.REJECTED.wireValue())
             .fillPrice(0).fillQuantity(0).leavesQuantity(0).cumulativeQuantity(0)
             .eventSeqNo(0).receiptTimestampNs(0).executionTimestampNs(0).clOrdId("")
             .refusal(command.commandType(), reason.wireValue());
        results.add(event);
    }

    private void emitReplaceEvent(final long orderId, final int sessionId, final long leavesQty,
                                  final long cumQty, final List<MatchingEvent> results) {
        ClobMatchingEngine.MutableMatchingEventImpl event = claimEvent();
        event.eventType(1).orderId(orderId).sessionId(sessionId).execType(ExecType.REPLACE.wireValue())
             .fillPrice(0).fillQuantity(0).leavesQuantity(leavesQty).cumulativeQuantity(cumQty)
             .eventSeqNo(0).receiptTimestampNs(0).executionTimestampNs(0).clOrdId("");
        results.add(event);
    }

    private void emitCancelledEvent(final long orderId, final int sessionId, final long leavesQty,
                                    final long cumQty, final RefusalReason reason,
                                    final List<MatchingEvent> results) {
        emitCancelledEvent(orderId, sessionId, leavesQty, cumQty, results);
        ((ClobMatchingEngine.MutableMatchingEventImpl) results.get(results.size() - 1))
                .refusal(0, reason.wireValue());
    }

    private void emitCancelledEvent(final long orderId, final int sessionId, final long leavesQty,
                                    final long cumQty, final List<MatchingEvent> results) {
        ClobMatchingEngine.MutableMatchingEventImpl event = claimEvent();
        event.eventType(1).orderId(orderId).sessionId(sessionId).execType(ExecType.CANCELLED.wireValue())
             .fillPrice(0).fillQuantity(0).leavesQuantity(leavesQty).cumulativeQuantity(cumQty)
             .eventSeqNo(0).receiptTimestampNs(0).executionTimestampNs(0).clOrdId("");
        results.add(event);
    }

    /// T-0210: writes this instrument's live orders to a venue snapshot — every order state
    /// (ascending orderId), the per-participant / firm / account order lists in their current order,
    /// and the All-Or-None facility in time priority. The book entries themselves are written by
    /// `ClobMatchingEngine`, stops by `StopList`.
    ///
    /// @param out the snapshot
    void writeSnapshot(final SnapshotBuffer out) {
        long[] ids = new long[orderStates.size()];
        int n = 0;
        for (Long2ObjectHashMap<OrderState>.KeyIterator it = orderStates.keySet().iterator(); it.hasNext();) {
            ids[n++] = it.nextLong();
        }
        Arrays.sort(ids, 0, n);
        out.putInt(n);
        for (int i = 0; i < n; i++) {
            SnapshotSections.writeState(out, orderStates.get(ids[i]));
        }
        SnapshotSections.writeIndex(out, sessionOrders);
        SnapshotSections.writeIndex(out, firmOrders);
        SnapshotSections.writeIndex(out, accountOrders);
        out.putInt(aonFifo.size());
        for (int i = 0; i < aonFifo.size(); i++) {
            out.putLong(aonFifo.getLong(i));
        }
    }

    /// T-0210: restores the section written by [#writeSnapshot] into this (empty) order manager.
    ///
    /// @param in the snapshot
    /// @param entryPool the engine's book-entry pool, for pending iceberg refill entries
    void restoreSnapshot(final SnapshotBuffer in, final OrderEntryPool entryPool) {
        int n = in.getInt();
        for (int i = 0; i < n; i++) {
            OrderState state = statePool.claim();
            if (state == null) {
                throw new IllegalStateException("Order-state pool exhausted restoring a snapshot");
            }
            state.reset();
            SnapshotSections.readState(in, state, entryPool);
            orderStates.put(state.orderId(), state);
            if (state.aonResting()) {
                restingAonByOrderId.put(state.orderId(), state);
            }
        }
        SnapshotSections.readIndex(in, sessionOrders);
        SnapshotSections.readIndex(in, firmOrders);
        SnapshotSections.readIndex(in, accountOrders);
        int aon = in.getInt();
        for (int i = 0; i < aon; i++) {
            aonFifo.addLong(in.getLong());
        }
    }

    /// Resets all order state. Test-only.
    ///
    /// @param engine the CLOB engine to reset
    public void reset(final ClobMatchingEngine engine) {
        // Return all OrderState objects to the pool
        for (final OrderState state : orderStates.values()) {
            statePool.release(state);
        }
        orderStates.clear();
        sessionOrders.clear();
        firmOrders.clear();
        accountOrders.clear();
        restingAonByOrderId.clear();
        aonFifo.clear();
        localResults.clear();
        eventPoolUsed = 0;

        // Clear the matching engine order book
        engine.reset();

        // Clear the stop list
        stopList.clear();
    }

    // -------------------------------------------------------------------------
    // T-0044 — All-Or-None facility (off-ladder resting + re-evaluation)
    // -------------------------------------------------------------------------

    /// Removes the given orderId from the AON facility. No-op if not parked.
    private void removeFromAonFacility(final long orderId) {
        if (restingAonByOrderId.remove(orderId) == null) {
            return;
        }
        int idx = aonFifo.indexOf(orderId);
        if (idx >= 0) {
            // Preserve FIFO order: shift, not swap. The list is small in practice.
            aonFifo.removeAt(idx);
        }
    }

    /// Returns the current AON facility depth (number of off-ladder orders awaiting full fill).
    /// Package-private for matching-layer diagnostics and tests.
    int aonRestingCount() {
        return aonFifo.size();
    }

    /// Re-evaluates every order parked in the AON facility against the current book
    /// state. Called by `InstrumentProcessor` after each matching cycle (and after stop
    /// triggers fire). FIFO order: the oldest resting AON is offered the available
    /// liquidity first, so an AON that lights up consumes contra liquidity ahead of
    /// any younger AON that might otherwise have matched the same level.
    ///
    /// Filling semantics: an AON whose `computeFillableQty` against the current book
    /// returns at least its `leavesQty` is re-submitted to the engine via the supplied
    /// synthetic command and fully filled in one sweep; the resulting events are
    /// merged into `results` exactly as for an aggressive new order.
    ///
    /// @param syntheticCommand pre-allocated synthetic command (mutated in place)
    /// @param engine the CLOB engine for this instrument
    /// @param results event sink — fill events are appended here, in FIFO order
    public void reEvaluateAonFacility(final SyntheticMatchingCommand syntheticCommand,
                                      final ClobMatchingEngine engine,
                                      final List<MatchingEvent> results) {
        if (aonFifo.isEmpty()) {
            return;
        }
        // Snapshot FIFO order so removals during iteration don't disturb indexing.
        long[] snapshot = aonFifo.toLongArray();
        for (final long orderId : snapshot) {
            OrderState state = restingAonByOrderId.get(orderId);
            if (state == null || state.leavesQty() <= 0
                    || state.status() != OrderState.WORKING) {
                continue;
            }

            // Build the sweep command from the parked OrderState. We deliberately
            // route through the LIMIT path (not the original OrderType, which may
            // have been IOC/FOK when it arrived) — AON-IOC and AON-FOK are caught
            // at submission and never enter the facility, so anything resting here
            // is DAY/GTC/GTD with explicit limit price semantics.
            syntheticCommand.reset();
            syntheticCommand
                    .commandType(CommandType.NEW_ORDER.wireValue())
                    .sessionId(state.sessionId())
                    .instrumentId(0) // unused inside the engine; InstrumentProcessor scopes per-instrument
                    .orderId(orderId)
                    .side(state.side())
                    .orderType(OrderType.LIMIT.wireValue())
                    .accountId(state.accountId())
                    .firmId(state.firmId())
                    .price(state.price())
                    .stopPrice(0)
                    .quantity(state.leavesQty())
                    .displayQuantity(0)
                    .minQuantity(0)
                    .receiptTimestampNs(0)
                    .clOrdId("");

            long fillable = engine.computeFillableQty(syntheticCommand);
            if (fillable < state.leavesQty()) {
                continue;
            }

            // Predicate passed — release from the facility before re-submission so
            // the merge path can release state on full fill without leaving a dangling
            // facility entry.
            removeFromAonFacility(orderId);
            state.aonResting(false);

            int engineEventCount = engine.submitCounted(syntheticCommand);
            mergeAndUpdateState(state, engine, engineEventCount, results);
        }
    }
}
