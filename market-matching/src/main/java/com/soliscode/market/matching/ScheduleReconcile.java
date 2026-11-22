/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.TradingState;

/// T-0242 (ADR-040, misfire policy "Reconcile") — brings an instrument to the trading state its
/// schedule gives for the present moment, when the venue starts. T-0250: also where the matching
/// layer tells the schedule's moves from an operator's, so that the schedule never moves an
/// instrument that is halted or suspended, and an operator's resume reaches the scheduled state.
///
/// The trading scheduler sends an ordinary `STATE_TRANSITION` marked as a reconciliation
/// (`minQuantity` = [#MARKER]). The scheduler does not know the state the instrument is in:
/// after a restart that is whatever the command log left. So the decision is made here, where
/// the state is owned:
///
///   - An instrument that an operator halted or suspended stays so. The schedule does not
///     override an operator.
///   - An instrument already in the scheduled state is left alone, and nothing is announced.
///     So is one in `PRE_OPEN` when the schedule gives `CLOSED`: the end-of-day run put it
///     there for its next trading day (T-0238).
///     (An auction call gets the deadline the scheduler worked out: the one in the command log
///     is a `nanoTime` of a process that no longer runs.)
///   - Otherwise the instrument is put into the scheduled state directly, whether or not the
///     state it was left in leads there by the usual transitions: the boundaries between were
///     missed and are not replayed. Matching is not switched on over a crossed book (ADR-039):
///     the book is uncrossed first, or the instrument stays as it is.
///
/// It acts only on the command and on engine state, so a replay of the command log reaches the
/// same state.
///
/// Thread safety: stateless; called on the processor's matching thread.
final class ScheduleReconcile {

    /// The value of `minQuantity` that marks a `STATE_TRANSITION` as a reconciliation.
    static final long MARKER = 1L;

    /// The value of `minQuantity` that marks a `STATE_TRANSITION` as a scheduled open: an
    /// instrument still `CLOSED` goes through `PRE_OPEN` first (T-0244).
    static final long VIA_PRE_OPEN = 2L;

    /// The value of `minQuantity` that marks a `STATE_TRANSITION` as one of the schedule's other
    /// moves (T-0250): a pre-close, a closing uncross, the post-close end, an intraday auction, the
    /// end-of-day run's move to `PRE_OPEN`.
    static final long SCHEDULED = 3L;

    /// The value of `minQuantity` that marks a `STATE_TRANSITION` as an operator's resume to the
    /// state the schedule gives for the moment (T-0250); see [#resume].
    static final long RESUME = 4L;

    private static final Logger LOG = LoggerFactory.getLogger(ScheduleReconcile.class);

    private ScheduleReconcile() {
    }

    /// Looks at how a `STATE_TRANSITION` is marked (`minQuantity`) before it is applied.
    ///
    ///   - Unmarked: an ordinary transition. It is applied if the transition table allows it.
    ///   - [#MARKER]: a start-up reconciliation; see [#prepare].
    ///   - [#VIA_PRE_OPEN] and [#SCHEDULED]: a move of the schedule. It does not move an
    ///     instrument that is `HALTED` or `SUSPENDED` (T-0250, Rule PH-9); see [#hold].
    ///     A scheduled open ([#VIA_PRE_OPEN], T-0244) of an instrument still `CLOSED`, which
    ///     leads only to `PRE_OPEN`, takes it through `PRE_OPEN` first, so that the open that
    ///     follows is a legal transition. The end-of-day run usually has put it there already;
    ///     this covers the day it did not.
    ///   - [#RESUME]: an operator's resume to the scheduled state; see [#resume].
    ///
    /// @param processor the instrument's processor
    /// @param marker the command's `minQuantity`
    /// @param target the state the command moves to
    /// @param subPhase the auction sub-phase the command moves to
    /// @param auctionUncrossDeadlineNanos for an auction call, the `nanoTime` of its uncross
    /// @return `true` if the caller is to apply the transition to `target`
    static boolean admit(final InstrumentProcessor processor, final long marker, final TradingState target,
            final AuctionSubPhase subPhase, final long auctionUncrossDeadlineNanos) {
        if (marker == MARKER) {
            return prepare(processor, target, subPhase, auctionUncrossDeadlineNanos);
        }
        if (marker == RESUME) {
            return resume(processor, target, subPhase);
        }
        if ((marker == VIA_PRE_OPEN || marker == SCHEDULED) && isStopped(processor.stateStore().getState())) {
            hold(processor, target);
            return false;
        }
        if (marker == VIA_PRE_OPEN && processor.stateStore().getState() == TradingState.CLOSED) {
            processor.handleStateTransition(TradingState.PRE_OPEN, AuctionSubPhase.NONE);
        }
        return true;
    }

    /// Whether the instrument is stopped: halted or suspended. Only an operator moves it on.
    static boolean isStopped(final TradingState state) {
        return state == TradingState.HALTED || state == TradingState.SUSPENDED;
    }

    /// T-0250 (Rule PH-9) — a move of the schedule reaches an instrument that is halted or
    /// suspended. Nothing changes: the halt is the operator's, whoever's it was (an operator, the
    /// circuit breaker's daily cap, an uncross that could not clear the book), and it lasts until
    /// an operator lifts it, across the close and the next open.
    ///
    /// The state the instrument stays in is announced, which corrects whoever assumed the move.
    /// When the move was the end of the instrument's trading day (the schedule's `CLOSED`), the
    /// announcement says so ([com.soliscode.market.api.MatchingEvent#PHASE_CHANGE_TRADING_DAY_ENDED]):
    /// the session layer then closes out the day as at a close (Day orders, good-till-date orders,
    /// the venue's end of day), and the instrument stays halted.
    private static void hold(final InstrumentProcessor processor, final TradingState target) {
        InstrumentStateStore store = processor.stateStore();
        boolean dayEnded = target == TradingState.CLOSED;
        LOG.info("Instrument {}: schedule gives {}, but the instrument is {}; it stays {}{}",
                processor.instrumentId, target, store.getState(), store.getState(),
                dayEnded ? " (its trading day has ended)" : "");
        processor.announceStateHeld(dayEnded);
    }

    /// T-0250 (Rule PH-9) — an operator lifts a halt or a suspension, and the instrument goes to
    /// the state its schedule gives for this moment (`target`, worked out where the schedule is
    /// known): `CONTINUOUS` in its session, the closing auction call from its pre-close to its
    /// closing uncross, `CLOSED` outside its trading hours. Those are reached directly, whether or
    /// not the transition table leads there from `HALTED`. Matching is not switched on over a
    /// crossed book (Rule PH-13): the book is uncrossed first, or the resume is refused and the
    /// instrument stays as it is.
    ///
    /// An instrument that is not halted or suspended takes the transition as an ordinary one.
    ///
    /// @return `true` if the caller is to apply the transition to `target`
    private static boolean resume(final InstrumentProcessor processor, final TradingState target,
            final AuctionSubPhase subPhase) {
        InstrumentStateStore store = processor.stateStore();
        TradingState from = store.getState();
        if (!isStopped(from)) {
            return true;
        }
        if (InstrumentProcessor.isMatchingState(target) && !CrossedBookGuard.uncrossBeforeMatching(processor, target)) {
            LOG.warn("Instrument {}: resume to {} refused, the book cannot be uncrossed; it stays {}",
                    processor.instrumentId, target, from);
            processor.announceStateHeld(false);
            return false;
        }
        LOG.info("Instrument {}: resumed from {} to the state the schedule gives: {} ({})",
                processor.instrumentId, from, target, subPhase);
        store.setAuctionUncrossDeadlineNanos(0L);
        store.force(target, subPhase);
        return true;
    }

    /// Logs a transition the table does not allow (T-0244). Nothing about the instrument changes.
    ///
    /// @param processor the instrument's processor
    /// @param target the state that was asked for
    static void refused(final InstrumentProcessor processor, final TradingState target) {
        LOG.warn("Instrument {}: transition {} -> {} is not allowed; refused, the instrument stays {}",
                processor.instrumentId, processor.stateStore().getState(), target,
                processor.stateStore().getState());
    }

    /// Decides whether the instrument is to be moved to the scheduled state, and if so prepares
    /// it so that the transition which follows is applied whatever state it was in.
    ///
    /// @param processor the instrument's processor
    /// @param target the state the schedule gives for now
    /// @param subPhase the auction sub-phase the schedule gives for now
    /// @param auctionUncrossDeadlineNanos for an auction call, the `nanoTime` of its uncross
    /// @return `true` if the caller is to apply the transition to `target`; `false` if the
    ///         instrument stays as it is
    static boolean prepare(final InstrumentProcessor processor, final TradingState target,
            final AuctionSubPhase subPhase, final long auctionUncrossDeadlineNanos) {
        InstrumentStateStore store = processor.stateStore();
        TradingState from = store.getState();
        if (isStopped(from)) {
            LOG.info("Instrument {}: schedule gives {}, but the instrument is {}; left as it is",
                    processor.instrumentId, target, from);
            return false;
        }
        if (store.isAuctionState() && store.getSubPhase() == AuctionSubPhase.UNCROSSING) {
            return false;
        }
        if (target == TradingState.CLOSED && from == TradingState.PRE_OPEN) {
            // T-0238: the end-of-day run leaves an instrument in PRE_OPEN for its next trading
            // day. Outside trading hours that is where it belongs: matching is off either way.
            return false;
        }
        if (from == target && store.getSubPhase() == subPhase) {
            if (subPhase == AuctionSubPhase.COLLECTING && auctionUncrossDeadlineNanos > 0L) {
                store.setAuctionUncrossDeadlineNanos(auctionUncrossDeadlineNanos);
            }
            return false;
        }
        if (InstrumentProcessor.isMatchingState(target) && !InstrumentProcessor.isMatchingState(from)
                && !CrossedBookGuard.uncrossBeforeMatching(processor, target)) {
            LOG.warn("Instrument {}: schedule gives {}, but the book cannot be uncrossed; left {}",
                    processor.instrumentId, target, from);
            return false;
        }
        LOG.info("Instrument {}: reconciled to the schedule: {} ({}) -> {} ({})",
                processor.instrumentId, from, store.getSubPhase(), target, subPhase);
        store.setAuctionUncrossDeadlineNanos(0L);
        store.force(target, subPhase);
        return true;
    }
}
