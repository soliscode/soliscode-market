package com.soliscode.market.matching;

import java.util.Arrays;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.NonContPhaseAction;
import com.soliscode.market.api.PegType;
import com.soliscode.market.api.Side;
import com.soliscode.market.api.TradingState;

/// Feature 025 — Peg order support, lifted out of `InstrumentProcessor`.
///
/// All methods are static and take the owning `InstrumentProcessor` as the
/// first parameter; the peg state still lives on the processor (package-private
/// fields). This keeps `InstrumentProcessor` below the 2000-line cap (T-0094)
/// without changing observable behaviour: peg state, the public
/// `initPegSupport` API, and the package-private `computeEffectivePrice` hook
/// used by unit tests are unchanged.
final class PegSupport {

    static final int PEG_INDEX_COUNT = 6;

    /// Sentinel: effective price cannot be computed (reference price absent).
    static final long PRICE_ABSENT = -1L;

    private static final Logger LOG = LoggerFactory.getLogger(PegSupport.class);

    private PegSupport() {}

    /// Called after `OrderManager` processes a NEW_ORDER with pegType != 0.
    /// Registers the order in the peg index (resting) or dormant list.
    static void onNewPegOrder(final InstrumentProcessor proc,
                              final MatchingCommand command,
                              final long preBestBid, final long preBestAsk) {
        // Only act if the engine emitted an ExecType=NEW (order was accepted and rested)
        // and the order survived (not immediately fully filled or cancelled).
        OrderState state = proc.orderManager.getState(command.orderId());
        if (state == null) {
            // Order was fully filled or rejected immediately — no peg tracking needed
            return;
        }

        // Copy peg fields from command into state
        state.pegType((byte) command.pegType())
             .pegOffset(command.pegOffset())
             .pegLimitPrice(command.pegLimitPrice());

        // BID_PEG / ASK_PEG use pre-insertion prices: the peg has already been placed in the
        // book, so using post-insertion prices would let it reference itself — always valid
        // but semantically wrong (the order should peg to the existing market, not itself).
        //
        // MID_PEG is different: it needs *both* sides to compute a midpoint. When the peg
        // itself becomes the best bid (or ask), it legitimately provides one side while the
        // other side must still be independently present. Using pre-insertion prices here
        // would see an absent bid side and incorrectly dormant the order.
        long effectiveBid = (PegType.fromWire((byte) command.pegType()) == PegType.MID_PEG)
                ? proc.matchingEngine.bids().bestPrice()
                : preBestBid;
        long effectiveAsk = (PegType.fromWire((byte) command.pegType()) == PegType.MID_PEG)
                ? proc.matchingEngine.asks().bestPrice()
                : preBestAsk;
        long effectivePrice = computeEffectivePrice(proc, state, effectiveBid, effectiveAsk);

        if (effectivePrice == PRICE_ABSENT) {
            // Reference unavailable — move to dormant
            // The engine already rested it at the command price; remove from book first
            OrderEntry entry = (state.side() == Side.BUY.wireValue())
                    ? proc.matchingEngine.bids().remove(command.orderId(), state.price())
                    : proc.matchingEngine.asks().remove(command.orderId(), state.price());
            if (entry != null) {
                // Store entry for later re-activation rather than releasing to pool
                proc.dormantEntries.put(command.orderId(), entry);
            }
            proc.dormantPegList.addDormant(command.orderId(), state.pegType(),
                    (byte) state.side(), DormantEntry.REFERENCE_UNAVAILABLE);
            state.isDormant(true);
        } else {
            // Reprice to effective price if it differs from the command price
            if (effectivePrice != state.price()) {
                OrderBook pegBook = (state.side() == Side.BUY.wireValue())
                        ? proc.matchingEngine.bids() : proc.matchingEngine.asks();
                if (!pegBook.canMoveLevel(state.price(), effectivePrice)) {
                    // T-0222: no level can be created at the pegged price. The order waits
                    // dormant; a later pass activates it when there is room.
                    moveBookToDormant(proc, command.orderId(), state, DormantEntry.PRICE_LEVEL_LIMIT);
                    return;
                }
                OrderEntry entry = (state.side() == Side.BUY.wireValue())
                        ? proc.matchingEngine.bids().remove(command.orderId(), state.price())
                        : proc.matchingEngine.asks().remove(command.orderId(), state.price());
                if (entry != null) {
                    entry.price(effectivePrice)
                         .entryNanos(proc.matchingEngine.clock().nanos());
                    if (state.side() == Side.BUY.wireValue()) {
                        proc.matchingEngine.bids().insert(entry);
                    } else {
                        proc.matchingEngine.asks().insert(entry);
                    }
                    state.price(effectivePrice);
                }
            }
            // Register in peg index
            int subIdx = resolveSubArrayIndex(state.pegType(), (byte) state.side());
            if (subIdx >= 0) {
                pegIndexAppend(proc, subIdx, command.orderId(), state);
            }
        }
    }

    /// Propagates new peg params from a CANCEL_REPLACE command into OrderState, then
    /// reprices (or dormants) the order according to the updated params.
    static void onCancelReplacePegOrder(final InstrumentProcessor proc,
                                        final MatchingCommand command,
                                        final byte oldPegType, final int oldSubIdx,
                                        final boolean wasDormant) {
        long orderId = command.orderId();
        OrderState state = proc.orderManager.getState(orderId);

        if (state == null) {
            // Order fully filled during OrderManager re-submit. removeFilledPegOrders
            // skips the aggressor, so we must clean up pegIndex manually here.
            if (!wasDormant && oldSubIdx >= 0) {
                pegIndexRemoveById(proc, oldSubIdx, orderId);
            }
            return;
        }

        // Determine effective new peg params: use command values if a new pegType was
        // sent; otherwise preserve the existing values from state.
        byte newPegType   = (command.pegType() != 0) ? (byte) command.pegType() : oldPegType;
        int  newPegOffset = (command.pegType() != 0) ? command.pegOffset()      : state.pegOffset();
        long newPegLimit  = (command.pegType() != 0) ? command.pegLimitPrice()  : state.pegLimitPrice();

        boolean pegTypeChanged = (newPegType != oldPegType);

        // Remove from old sub-array when the peg type changes (and order was resting).
        if (pegTypeChanged && !wasDormant) {
            pegIndexSwapRemove(proc, oldSubIdx, state);
            // state.pegIndexSlot() is now -1
        }

        // Commit updated peg fields to state.
        state.pegType(newPegType).pegOffset(newPegOffset).pegLimitPrice(newPegLimit);

        // Evaluate effective price with the new params.
        long bestBid = proc.matchingEngine.bids().bestPrice();
        long bestAsk = proc.matchingEngine.asks().bestPrice();
        long effectivePrice = computeEffectivePrice(proc, state, bestBid, bestAsk);

        if (effectivePrice == PRICE_ABSENT) {
            // Move to dormant (handles book removal and dormant-list registration).
            // pegIndexSwapRemove inside moveBookToDormant is a no-op when pegIndexSlot == -1
            // (covers the pegTypeChanged and wasDormant cases where slot was already cleared).
            if (!state.isDormant()) {
                moveBookToDormant(proc, orderId, state, DormantEntry.REFERENCE_UNAVAILABLE);
            }
        } else {
            // Order is active. Register in the correct sub-array if needed.
            int newSubIdx = resolveSubArrayIndex(newPegType, (byte) state.side());
            if ((wasDormant || pegTypeChanged) && newSubIdx >= 0) {
                pegIndexAppend(proc, newSubIdx, orderId, state);
            }
            // Reprice in the book if the new effective price differs from the current resting price.
            long currentPrice = state.price();
            if (effectivePrice != currentPrice) {
                OrderBook book = (state.side() == Side.BUY.wireValue())
                        ? proc.matchingEngine.bids() : proc.matchingEngine.asks();
                if (!book.canMoveLevel(currentPrice, effectivePrice)) {
                    // T-0222: see onNewPegOrder.
                    moveBookToDormant(proc, orderId, state, DormantEntry.PRICE_LEVEL_LIMIT);
                    return;
                }
                OrderEntry entry = book.remove(orderId, currentPrice);
                if (entry != null) {
                    entry.price(effectivePrice).entryNanos(proc.matchingEngine.clock().nanos());
                    book.insert(entry);
                    state.price(effectivePrice);
                }
            }
        }
    }

    /// Scans fill events for passive peg orders that were fully filled and removes
    /// them from the peg index. Must be called before OrderState is freed.
    static void removeFilledPegOrders(final InstrumentProcessor proc,
                                      final List<MatchingEvent> events,
                                      final long aggressorOrderId) {
        for (int i = 0, n = events.size(); i < n; i++) {
            MatchingEvent ev = events.get(i);
            if (ev.orderId() == aggressorOrderId) {
                continue;
            }
            int et = ev.execType();
            if ((et == ExecType.FILL.wireValue() || et == ExecType.PARTIAL_FILL.wireValue())
                    && ev.leavesQuantity() == 0) {
                // Passive order fully filled — remove from peg index if it was a peg
                pegIndexRemoveById(proc, ev.orderId());
            }
        }
    }

    /// Runs all reprice passes after a book-changing operation.
    static void runRepricePasses(final InstrumentProcessor proc,
                                 final long preBid, final long preAsk,
                                 final long postBid, final long postAsk, final int depth) {
        if (depth >= proc.pegConfig.cascadeDepthLimit()) {
            LOG.warn("Peg cascade depth limit {} reached for instrument {}",
                     proc.pegConfig.cascadeDepthLimit(), proc.instrumentId);
            return;
        }
        boolean bidChanged = (preBid != postBid);
        boolean askChanged = (preAsk != postAsk);

        if (bidChanged) {
            runBidPegPass(proc, postBid, postAsk);
            runMidPegPass(proc, postBid, postAsk);
            runMarketPegSellPass(proc, postBid, postAsk);
        }
        if (askChanged) {
            runAskPegPass(proc, postBid, postAsk);
            if (!bidChanged) {
                runMidPegPass(proc, postBid, postAsk);
            }
            runMarketPegBuyPass(proc, postBid, postAsk);
        }
        runDormantActivation(proc, postBid, postAsk);

        long newBid = proc.matchingEngine.bids().bestPrice();
        long newAsk = proc.matchingEngine.asks().bestPrice();
        if (newBid != postBid || newAsk != postAsk) {
            runRepricePasses(proc, postBid, postAsk, newBid, newAsk, depth + 1);
        }
    }

    private static void runBidPegPass(final InstrumentProcessor proc,
                                       final long bestBid, final long bestAsk) {
        int size = proc.pegIndexSizes[InstrumentProcessor.PEG_IDX_BID];
        int i = 0;
        while (i < size) {
            long orderId = proc.pegIndex[InstrumentProcessor.PEG_IDX_BID][i];
            OrderState state = proc.orderManager.getState(orderId);
            if (state == null) { i++; continue; }
            repriceOrDormant(proc, orderId, state, bestBid, bestAsk);
            int newSize = proc.pegIndexSizes[InstrumentProcessor.PEG_IDX_BID];
            if (newSize < size) { size = newSize; } else { i++; }
        }
    }

    private static void runAskPegPass(final InstrumentProcessor proc,
                                       final long bestBid, final long bestAsk) {
        int size = proc.pegIndexSizes[InstrumentProcessor.PEG_IDX_ASK];
        int i = 0;
        while (i < size) {
            long orderId = proc.pegIndex[InstrumentProcessor.PEG_IDX_ASK][i];
            OrderState state = proc.orderManager.getState(orderId);
            if (state == null) { i++; continue; }
            repriceOrDormant(proc, orderId, state, bestBid, bestAsk);
            int newSize = proc.pegIndexSizes[InstrumentProcessor.PEG_IDX_ASK];
            if (newSize < size) { size = newSize; } else { i++; }
        }
    }

    private static void runMidPegPass(final InstrumentProcessor proc,
                                       final long bestBid, final long bestAsk) {
        int size = proc.pegIndexSizes[InstrumentProcessor.PEG_IDX_MID];
        int i = 0;
        while (i < size) {
            long orderId = proc.pegIndex[InstrumentProcessor.PEG_IDX_MID][i];
            OrderState state = proc.orderManager.getState(orderId);
            if (state == null) { i++; continue; }
            repriceOrDormant(proc, orderId, state, bestBid, bestAsk);
            int newSize = proc.pegIndexSizes[InstrumentProcessor.PEG_IDX_MID];
            if (newSize < size) { size = newSize; } else { i++; }
        }
    }

    private static void runMarketPegBuyPass(final InstrumentProcessor proc,
                                             final long bestBid, final long bestAsk) {
        int size = proc.pegIndexSizes[InstrumentProcessor.PEG_IDX_MARKET_BUY];
        int i = 0;
        while (i < size) {
            long orderId = proc.pegIndex[InstrumentProcessor.PEG_IDX_MARKET_BUY][i];
            OrderState state = proc.orderManager.getState(orderId);
            if (state == null) { i++; continue; }
            repriceOrDormant(proc, orderId, state, bestBid, bestAsk);
            int newSize = proc.pegIndexSizes[InstrumentProcessor.PEG_IDX_MARKET_BUY];
            if (newSize < size) { size = newSize; } else { i++; }
        }
    }

    private static void runMarketPegSellPass(final InstrumentProcessor proc,
                                              final long bestBid, final long bestAsk) {
        int size = proc.pegIndexSizes[InstrumentProcessor.PEG_IDX_MARKET_SEL];
        int i = 0;
        while (i < size) {
            long orderId = proc.pegIndex[InstrumentProcessor.PEG_IDX_MARKET_SEL][i];
            OrderState state = proc.orderManager.getState(orderId);
            if (state == null) { i++; continue; }
            repriceOrDormant(proc, orderId, state, bestBid, bestAsk);
            int newSize = proc.pegIndexSizes[InstrumentProcessor.PEG_IDX_MARKET_SEL];
            if (newSize < size) { size = newSize; } else { i++; }
        }
    }

    /// T-0065 — Walks the LAST-peg index and re-runs `repriceOrDormant` against
    /// the engine's current `lastTradePx`. Called from `processCommand` whenever
    /// `lastTradePx` changes (a print occurred).
    static void runLastPegPass(final InstrumentProcessor proc,
                                final long bestBid, final long bestAsk) {
        int size = proc.pegIndexSizes[InstrumentProcessor.PEG_IDX_LAST];
        int i = 0;
        while (i < size) {
            long orderId = proc.pegIndex[InstrumentProcessor.PEG_IDX_LAST][i];
            OrderState state = proc.orderManager.getState(orderId);
            if (state == null) { i++; continue; }
            repriceOrDormant(proc, orderId, state, bestBid, bestAsk);
            int newSize = proc.pegIndexSizes[InstrumentProcessor.PEG_IDX_LAST];
            if (newSize < size) { size = newSize; } else { i++; }
        }
    }

    private static void runDormantActivation(final InstrumentProcessor proc,
                                              final long bestBid, final long bestAsk) {
        for (int subIdx = 0; subIdx < DormantPegList.SUB_ARRAY_COUNT; subIdx++) {
            long[] ids  = proc.dormantPegList.subArray(subIdx);
            int    size = proc.dormantPegList.sizeOf(subIdx);
            int i = 0;
            while (i < size) {
                long orderId = ids[i];
                OrderState state = proc.orderManager.getState(orderId);
                if (state == null) { i++; continue; }
                long newPrice = computeEffectivePrice(proc, state, bestBid, bestAsk);
                if (newPrice != PRICE_ABSENT) {
                    boolean left = true;
                    if (isMarketPegSmpConflict(proc, state)) {
                        smpCancelDormantPegOrder(proc, orderId, state);
                    } else {
                        left = activateFromDormant(proc, orderId, state, newPrice);
                    }
                    if (!left) {
                        // T-0222: still no room in the book; the order stays dormant.
                        i++;
                        continue;
                    }
                    size = proc.dormantPegList.sizeOf(subIdx);
                    // do NOT increment i — slot i now holds the swapped element
                } else {
                    i++;
                }
            }
        }
    }

    private static void repriceOrDormant(final InstrumentProcessor proc,
                                          final long orderId, final OrderState state,
                                          final long bestBid, final long bestAsk) {
        long newPrice = computeEffectivePrice(proc, state, bestBid, bestAsk);
        if (newPrice == PRICE_ABSENT) {
            moveBookToDormant(proc, orderId, state, DormantEntry.REFERENCE_UNAVAILABLE);
            return;
        }
        long currentPrice = state.price();
        if (newPrice == currentPrice) {
            return; // no change — preserve queue position (Rule PEG-9)
        }
        // SMP check: MARKET_PEG reprices to the contra-side best, which may belong to the same account
        if (isMarketPegSmpConflict(proc, state)) {
            smpCancelActivePegOrder(proc, orderId, state);
            return;
        }
        OrderBook book = (state.side() == Side.BUY.wireValue())
                ? proc.matchingEngine.bids() : proc.matchingEngine.asks();
        if (!book.canMoveLevel(currentPrice, newPrice)) {
            // T-0222: see onNewPegOrder.
            moveBookToDormant(proc, orderId, state, DormantEntry.PRICE_LEVEL_LIMIT);
            return;
        }
        OrderEntry entry = book.remove(orderId, currentPrice);
        if (entry != null) {
            entry.price(newPrice)
                 .entryNanos(proc.matchingEngine.clock().nanos());
            book.insert(entry);
            state.price(newPrice);
        }
    }

    /// Package-private for tests.
    static long computeEffectivePrice(final InstrumentProcessor proc,
                                      final OrderState state,
                                      final long bestBid, final long bestAsk) {
        long ref = getReferencePrice(proc, state.pegType(), (byte) state.side(), bestBid, bestAsk);
        if (ref == PRICE_ABSENT) {
            return PRICE_ABSENT;
        }

        long raw = ref + ((long) state.pegOffset() * proc.pegTickSize);
        if (raw <= 0) {
            return PRICE_ABSENT;
        }

        long cap = state.pegLimitPrice();
        if (cap != 0) {
            if (state.side() == Side.BUY.wireValue()) {
                raw = Math.min(raw, cap);
            } else {
                raw = Math.max(raw, cap);
            }
        }
        return raw;
    }

    private static long getReferencePrice(final InstrumentProcessor proc,
                                           final byte pegType, final byte side,
                                           final long bestBid, final long bestAsk) {
        PegType pt = PegType.fromWire(pegType);
        return switch (pt) {
            case BID_PEG    -> (bestBid > 0 && bestBid != Long.MIN_VALUE)
                                ? bestBid : PRICE_ABSENT;
            case ASK_PEG    -> (bestAsk > 0 && bestAsk != Long.MIN_VALUE)
                                ? bestAsk : PRICE_ABSENT;
            case MID_PEG    -> computeMidpoint(proc, bestBid, bestAsk, side);
            case MARKET_PEG -> computeMarketPegRef(side, bestBid, bestAsk);
            case LAST_PEG   -> {
                // T-0065: reference price is the engine's last trade price.
                long lastPx = proc.matchingEngine.lastTradePx();
                yield (lastPx > 0 && lastPx != Long.MIN_VALUE)
                        ? lastPx : PRICE_ABSENT;
            }
            default         -> PRICE_ABSENT;
        };
    }

    private static long computeMidpoint(final InstrumentProcessor proc,
                                         final long bestBid, final long bestAsk, final byte side) {
        if (bestBid <= 0 || bestBid == Long.MIN_VALUE
                || bestAsk <= 0 || bestAsk == Long.MIN_VALUE) {
            return PRICE_ABSENT;
        }
        long sum = bestBid + bestAsk;
        long tSize = proc.pegTickSize;
        if (side == (byte) Side.BUY.wireValue()) {
            // floor to tick
            return (sum / 2 / tSize) * tSize;
        } else {
            // ceiling to tick
            return ((sum + 2 * tSize - 1) / 2 / tSize) * tSize;
        }
    }

    private static long computeMarketPegRef(final byte side, final long bestBid, final long bestAsk) {
        if (side == (byte) Side.BUY.wireValue()) {
            return (bestAsk > 0 && bestAsk != Long.MIN_VALUE) ? bestAsk : PRICE_ABSENT;
        } else {
            return (bestBid > 0 && bestBid != Long.MIN_VALUE) ? bestBid : PRICE_ABSENT;
        }
    }

    private static void moveBookToDormant(final InstrumentProcessor proc,
                                           final long orderId, final OrderState state,
                                           final byte dormancyReason) {
        OrderBook book = (state.side() == Side.BUY.wireValue())
                ? proc.matchingEngine.bids() : proc.matchingEngine.asks();
        OrderEntry entry = book.remove(orderId, state.price());
        if (entry != null) {
            // Preserve the entry rather than releasing it so we can re-insert on activation
            proc.dormantEntries.put(orderId, entry);
        }
        int subIdx = resolveSubArrayIndex(state.pegType(), (byte) state.side());
        pegIndexSwapRemove(proc, subIdx, state);
        proc.dormantPegList.addDormant(orderId, state.pegType(),
                (byte) state.side(), dormancyReason);
        state.isDormant(true);
    }

    /// Puts a dormant peg order back in the book at `effectivePrice`. Returns `false`, leaving
    /// the order dormant, when the book cannot create a level at that price (T-0222).
    private static boolean activateFromDormant(final InstrumentProcessor proc,
                                                final long orderId, final OrderState state,
                                                final long effectivePrice) {
        OrderBook targetBook = (state.side() == Side.BUY.wireValue())
                ? proc.matchingEngine.bids() : proc.matchingEngine.asks();
        if (!targetBook.canRestAt(effectivePrice)) {
            return false;
        }
        DormantEntry dormantEntry = proc.dormantPegList.remove(orderId);
        if (dormantEntry != null) {
            proc.dormantPegList.releaseEntry(dormantEntry);
        }
        state.isDormant(false);

        OrderEntry entry = proc.dormantEntries.remove(orderId);
        if (entry == null) {
            // Fallback: claim a new entry from pool (should not happen normally)
            entry = proc.matchingEngine.orderEntryPool().claim();
            if (entry == null) {
                return true;
            }
            entry.orderId(orderId)
                 .accountId(state.accountId())
                 .firmId(state.firmId())
                 .quantity(state.leavesQty())
                 .displayQty(state.displayQty())
                 .minQty(0);
        }
        entry.price(effectivePrice)
             .entryNanos(proc.matchingEngine.clock().nanos());

        OrderBook book = (state.side() == Side.BUY.wireValue())
                ? proc.matchingEngine.bids() : proc.matchingEngine.asks();
        book.insert(entry);
        state.price(effectivePrice);

        int subIdx = resolveSubArrayIndex(state.pegType(), (byte) state.side());
        if (subIdx >= 0) {
            pegIndexAppend(proc, subIdx, orderId, state);
        }
        return true;
    }

    // -------------------------------------------------------------------------
    // SMP helpers for MARKET_PEG reprice
    // -------------------------------------------------------------------------

    /// Returns true when repricing the MARKET_PEG order to the contra-side best price
    /// would be blocked by SMP. Returns false for all non-MARKET_PEG peg types.
    private static boolean isMarketPegSmpConflict(final InstrumentProcessor proc,
                                                    final OrderState state) {
        if (state.pegType() != PegType.MARKET_PEG.wireValue()) {
            return false;
        }
        OrderBook contra = (state.side() == Side.BUY.wireValue())
                ? proc.matchingEngine.asks() : proc.matchingEngine.bids();
        OrderEntry bestContra = contra.peekBest();
        return bestContra != null && proc.matchingEngine.isSmpConflict(
                state.accountId(), state.firmId(), bestContra);
    }

    /// Cancels an active (book-resting) MARKET_PEG order when SMP conflict is detected
    /// during a reprice pass. The order is still at its current price in the book.
    private static void smpCancelActivePegOrder(final InstrumentProcessor proc,
                                                  final long orderId, final OrderState state) {
        pegIndexSwapRemove(proc, resolveSubArrayIndex(state.pegType(), (byte) state.side()), state);
        proc.orderManager.cancelOrder(orderId, proc.matchingEngine, proc::routeEvent);
    }

    /// Cancels a dormant MARKET_PEG order when SMP conflict is detected during
    /// dormant activation. The order is not in the book — its entry is in dormantEntries.
    private static void smpCancelDormantPegOrder(final InstrumentProcessor proc,
                                                   final long orderId, final OrderState state) {
        DormantEntry dormantEntry = proc.dormantPegList.remove(orderId);
        if (dormantEntry != null) {
            proc.dormantPegList.releaseEntry(dormantEntry);
        }
        OrderEntry dormantOe = proc.dormantEntries.remove(orderId);
        if (dormantOe != null) {
            proc.matchingEngine.orderEntryPool().release(dormantOe);
        }
        state.isDormant(false);
        // orderManager.cancelOrder removes from state map and emits CANCELLED;
        // the order is not in the book so cancelOrderFromBook safely no-ops on book removal
        proc.orderManager.cancelOrder(orderId, proc.matchingEngine, proc::routeEvent);
    }

    static void pegIndexAppend(final InstrumentProcessor proc,
                                final int subIdx, final long orderId, final OrderState state) {
        int slot = proc.pegIndexSizes[subIdx];
        if (slot == proc.pegIndex[subIdx].length) {
            // T-0202: the index is pre-sized per instrument (a share of the venue-wide order pool),
            // so one instrument can outgrow it. Grow rather than fail; this allocates on the
            // matching thread, so it is logged — raise order-state-pool-size if it recurs.
            proc.pegIndex[subIdx] = Arrays.copyOf(proc.pegIndex[subIdx],
                    Math.max(16, proc.pegIndex[subIdx].length * 2));
            LOG.warn("Peg index for instrument {} grew to {} entries (sub-array {})",
                    proc.instrumentId, proc.pegIndex[subIdx].length, subIdx);
        }
        proc.pegIndex[subIdx][slot] = orderId;
        proc.pegIndexSizes[subIdx] = slot + 1;
        state.pegIndexSlot(slot);
    }

    static void pegIndexSwapRemove(final InstrumentProcessor proc,
                                    final int subIdx, final OrderState state) {
        if (subIdx < 0) {
            return;
        }
        int slot = state.pegIndexSlot();
        if (slot < 0) {
            return;
        }
        int last = proc.pegIndexSizes[subIdx] - 1;
        if (last < 0) {
            return;
        }
        if (slot != last) {
            long displaced = proc.pegIndex[subIdx][last];
            proc.pegIndex[subIdx][slot] = displaced;
            OrderState displacedState = proc.orderManager.getState(displaced);
            if (displacedState != null) {
                displacedState.pegIndexSlot(slot);
            }
        }
        proc.pegIndexSizes[subIdx] = last;
        state.pegIndexSlot(-1);
    }

    /// Removes a peg order from all sub-arrays by orderId (linear scan, cancel path).
    private static void pegIndexRemoveById(final InstrumentProcessor proc, final long orderId) {
        for (int subIdx = 0; subIdx < PEG_INDEX_COUNT; subIdx++) {
            int size = proc.pegIndexSizes[subIdx];
            for (int i = 0; i < size; i++) {
                if (proc.pegIndex[subIdx][i] == orderId) {
                    int last = size - 1;
                    if (i != last) {
                        long displaced = proc.pegIndex[subIdx][last];
                        proc.pegIndex[subIdx][i] = displaced;
                        OrderState displacedState = proc.orderManager.getState(displaced);
                        if (displacedState != null) {
                            displacedState.pegIndexSlot(i);
                        }
                    }
                    proc.pegIndexSizes[subIdx] = last;
                    return;
                }
            }
        }
    }

    /// Removes a peg order from a specific sub-array by orderId (linear scan).
    static void pegIndexRemoveById(final InstrumentProcessor proc,
                                    final int subIdx, final long orderId) {
        int size = proc.pegIndexSizes[subIdx];
        for (int i = 0; i < size; i++) {
            if (proc.pegIndex[subIdx][i] == orderId) {
                int last = size - 1;
                if (i != last) {
                    long displaced = proc.pegIndex[subIdx][last];
                    proc.pegIndex[subIdx][i] = displaced;
                    OrderState displacedState = proc.orderManager.getState(displaced);
                    if (displacedState != null) {
                        displacedState.pegIndexSlot(i);
                    }
                }
                proc.pegIndexSizes[subIdx] = last;
                return;
            }
        }
    }

    static int resolveSubArrayIndex(final byte pegType, final byte side) {
        PegType pt = PegType.fromWire(pegType);
        return switch (pt) {
            case BID_PEG    -> InstrumentProcessor.PEG_IDX_BID;
            case ASK_PEG    -> InstrumentProcessor.PEG_IDX_ASK;
            case MID_PEG    -> InstrumentProcessor.PEG_IDX_MID;
            case MARKET_PEG -> (side == (byte) Side.BUY.wireValue())
                               ? InstrumentProcessor.PEG_IDX_MARKET_BUY
                               : InstrumentProcessor.PEG_IDX_MARKET_SEL;
            case LAST_PEG   -> InstrumentProcessor.PEG_IDX_LAST;
            default         -> -1;
        };
    }

    static void applyPhaseToDormant(final InstrumentProcessor proc, final TradingState newPhase) {
        if (proc.pegConfig.nonContPhaseAction() == NonContPhaseAction.HOLD_DORMANT) {
            if (newPhase != TradingState.CONTINUOUS) {
                // Move all resting peg orders to dormant
                for (int subIdx = 0; subIdx < PEG_INDEX_COUNT; subIdx++) {
                    int size = proc.pegIndexSizes[subIdx];
                    for (int i = size - 1; i >= 0; i--) {
                        long orderId = proc.pegIndex[subIdx][i];
                        OrderState state = proc.orderManager.getState(orderId);
                        if (state != null) {
                            moveBookToDormant(proc, orderId, state,
                                    DormantEntry.NON_CONTINUOUS_PHASE);
                        }
                    }
                }
            } else {
                // Returning to CONTINUOUS — try to activate dormant orders
                long bestBid = proc.matchingEngine.bids().bestPrice();
                long bestAsk = proc.matchingEngine.asks().bestPrice();
                runDormantActivation(proc, bestBid, bestAsk);
            }
        }
    }
}
