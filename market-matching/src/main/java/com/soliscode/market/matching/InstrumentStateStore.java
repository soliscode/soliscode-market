/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Objects;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.RefusalReason;
import com.soliscode.market.api.TradingState;

/// Per-instrument trading state map (single-threaded matching-layer version).
///
/// Maintains the current `TradingState`, sub-phase, and daily intraday auction count
/// for one instrument. Called exclusively from the matching thread.
///
/// Thread safety: NOT thread-safe. Single-threaded access from the matching thread only.
public class InstrumentStateStore {

    private static final Logger LOG = LoggerFactory.getLogger(InstrumentStateStore.class);

    /// The transition table: the states each state may move to (Feature 016 Rule PH-1). A move to
    /// the same state is handled before it is read.
    private static final EnumMap<TradingState, EnumSet<TradingState>> LEGAL_TRANSITIONS = legalTransitions();

    /// Callback fired once per legal state transition (T-0102). Used by
    /// `InstrumentProcessor` to bridge transitions to the F-037 SBE
    /// `onSecurityState` listener. Illegal transitions (rejected by
    /// `isLegalTransition`) do NOT fire this callback — only successful
    /// state changes do.
    @FunctionalInterface
    public interface TransitionListener {
        /// Called after the new state has been applied to the store.
        ///
        /// @param newState the now-current `TradingState`
        void onTransition(TradingState newState);
    }

    private final int instrumentId;
    private volatile TradingState state;
    private volatile AuctionSubPhase subPhase;
    private int intradayAuctionCount;
    private @Nullable TransitionListener transitionListener;

    /// Monotonic-clock deadline (nanoseconds) for the current auction's
    /// uncross. Set by `InstrumentProcessor` when entering an auction
    /// `COLLECTING` sub-phase; consulted by `isNewOrderFrozen` /
    /// `isCancelFrozen`. Zero when no deadline is in effect.
    private long auctionUncrossDeadlineNanos;

    /// New-order freeze window in nanoseconds. When `> 0`, NEW_ORDER
    /// commands arriving within `newOrderFreezeNanos` of the upcoming
    /// uncross deadline are rejected. Zero disables the gate. Final —
    /// venue-wide configuration set at construction.
    private final long newOrderFreezeNanos;

    /// Cancel freeze window in nanoseconds. Symmetric to
    /// `newOrderFreezeNanos`, applied to CANCEL commands.
    private final long cancelFreezeNanos;

    /// T-0219 — whether a cancel/replace is refused in the states that gate a new order
    /// (halted, suspended, uncrossing, the auction freeze windows). Venue-wide configuration
    /// set at construction: one setting for all instruments.
    private final boolean cancelReplaceGated;

    /// Creates a state store for one instrument with freeze gates disabled
    /// (`newOrderFreezeNanos = cancelFreezeNanos = 0`). Test-fixture and
    /// legacy call sites use this constructor.
    ///
    /// @param instrumentIdArg the instrument ID
    /// @param initialState the initial trading state
    public InstrumentStateStore(final int instrumentIdArg, final TradingState initialState) {
        this(instrumentIdArg, initialState, 0L, 0L);
    }

    /// Creates a state store for one instrument with the given freeze windows.
    ///
    /// @param instrumentIdArg the instrument ID
    /// @param initialState the initial trading state
    /// @param newOrderFreezeNanosArg new-order freeze window in nanoseconds
    ///                            (`0` disables the gate)
    /// @param cancelFreezeNanosArg cancel freeze window in nanoseconds
    ///                          (`0` disables the gate)
    public InstrumentStateStore(final int instrumentIdArg, final TradingState initialState,
                                final long newOrderFreezeNanosArg, final long cancelFreezeNanosArg) {
        this(instrumentIdArg, initialState, newOrderFreezeNanosArg, cancelFreezeNanosArg, true);
    }

    /// Creates a state store for one instrument with the given freeze windows and
    /// cancel/replace gating.
    ///
    /// @param instrumentIdArg the instrument ID
    /// @param initialState the initial trading state
    /// @param newOrderFreezeNanosArg new-order freeze window in nanoseconds
    ///                            (`0` disables the gate)
    /// @param cancelFreezeNanosArg cancel freeze window in nanoseconds
    ///                          (`0` disables the gate)
    /// @param cancelReplaceGatedArg whether a cancel/replace is refused in the states that
    ///                           gate a new order (T-0219)
    public InstrumentStateStore(final int instrumentIdArg, final TradingState initialState,
                                final long newOrderFreezeNanosArg, final long cancelFreezeNanosArg,
                                final boolean cancelReplaceGatedArg) {
        this.cancelReplaceGated = cancelReplaceGatedArg;
        this.instrumentId = instrumentIdArg;
        this.state = initialState;
        this.subPhase = AuctionSubPhase.NONE;
        this.intradayAuctionCount = 0;
        this.newOrderFreezeNanos = newOrderFreezeNanosArg;
        this.cancelFreezeNanos = cancelFreezeNanosArg;
    }

    /// Returns the current trading state.
    ///
    /// @return the current `TradingState`
    public TradingState getState() { return state; }

    /// Returns the current auction sub-phase.
    ///
    /// @return the current `AuctionSubPhase`
    public AuctionSubPhase getSubPhase() { return subPhase; }

    /// Returns the intraday auction count for today.
    ///
    /// @return the intraday auction count
    public int getIntradayAuctionCount() { return intradayAuctionCount; }

    /// Transitions to the new state. Validates the transition is legal.
    /// If illegal, logs WARN and no-ops.
    ///
    /// @param newState the target trading state
    /// @param newSubPhase the target auction sub-phase
    public void transition(final TradingState newState, final AuctionSubPhase newSubPhase) {
        if (!isLegalTransition(state, newState)) {
            LOG.warn("Illegal state transition for instrument {}: {} -> {} (ignored)",
                    instrumentId, state, newState);
            return;
        }
        LOG.info("Instrument {} state transition: {} -> {} sub={}",
                instrumentId, state, newState, newSubPhase);
        if (newState == TradingState.INTRADAY_AUCTION && state != TradingState.INTRADAY_AUCTION) {
            intradayAuctionCount++;
        }
        this.state = newState;
        this.subPhase = newSubPhase;
        // T-0102: fan-out to the F-037 security-state listener if wired.
        // Fires on every legal transition (admin- and scheduler-driven).
        if (transitionListener != null) {
            transitionListener.onTransition(newState);
        }
    }

    /// T-0242 (ADR-040): puts the instrument into a state without a transition: no legality
    /// check and no listener. Used when the state is reconciled to the schedule at start-up,
    /// where the state the instrument was left in need not lead to the one the schedule gives.
    /// The transition that follows announces the state.
    ///
    /// @param newState the state
    /// @param newSubPhase the auction sub-phase
    void force(final TradingState newState, final AuctionSubPhase newSubPhase) {
        this.state = newState;
        this.subPhase = newSubPhase;
    }

    /// Whether [#transition] would accept a move to `target` from the current state.
    ///
    /// @param target the state to move to
    /// @return `true` if the transition is legal
    public boolean isLegalTransitionTo(final TradingState target) {
        return isLegalTransition(state, target);
    }

    /// Sets the transition listener (T-0102). Called by
    /// `InstrumentProcessor.setMatchingEventListener` when the F-037
    /// SBE MD subsystem is configured. Pass `null` to clear.
    ///
    /// @param listener the listener, or null to disable
    public void setTransitionListener(final @Nullable TransitionListener listener) {
        this.transitionListener = listener;
    }

    /// Public mutation entry point for `AdminCommandProcessor`.
    ///
    /// @param instrId the instrument ID (for logging)
    /// @param targetState the target trading state
    public void transition(final int instrId, final TradingState targetState) {
        transition(targetState, AuctionSubPhase.NONE);
    }

    /// Increments the intraday auction count; called when an intraday auction begins.
    public void incrementIntradayAuctionCount() {
        intradayAuctionCount++;
    }

    /// Resets daily counters; called at CLOSED -> PRE_OPEN transition.
    public void resetDailyCounters() {
        intradayAuctionCount = 0;
    }

    /// Force-resets to CONTINUOUS with NONE sub-phase. Test-only.
    public void resetToDefault() {
        this.state = TradingState.CONTINUOUS;
        this.subPhase = AuctionSubPhase.NONE;
        this.intradayAuctionCount = 0;
    }

    /// T-0210: writes the trading state to a venue snapshot.
    ///
    /// @param out the snapshot
    void writeSnapshot(final SnapshotBuffer out) {
        out.putInt(state.wireValue()).putInt(subPhase.wireValue()).putInt(intradayAuctionCount)
                .putLong(auctionUncrossDeadlineNanos);
    }

    /// T-0210: restores the section written by [#writeSnapshot], without a transition (no
    /// listener, no legality check).
    ///
    /// @param in the snapshot
    void restoreSnapshot(final SnapshotBuffer in) {
        TradingState restoredState = TradingState.fromWireValue(in.getInt());
        AuctionSubPhase restoredSubPhase = AuctionSubPhase.fromWireValue(in.getInt());
        if (restoredState == null || restoredSubPhase == null) {
            throw new IllegalStateException("Unknown trading state in snapshot for instrument " + instrumentId);
        }
        this.state = restoredState;
        this.subPhase = restoredSubPhase;
        this.intradayAuctionCount = in.getInt();
        this.auctionUncrossDeadlineNanos = in.getLong();
    }

    /// Sets the upcoming auction-uncross deadline in monotonic-clock nanoseconds.
    /// Producer-side; called by `InstrumentProcessor` when entering an auction
    /// `COLLECTING` sub-phase. Pass `0L` to clear (e.g., on transition out of
    /// the auction).
    ///
    /// @param deadlineNanos monotonic-clock deadline value, or `0` to clear
    public void setAuctionUncrossDeadlineNanos(final long deadlineNanos) {
        this.auctionUncrossDeadlineNanos = deadlineNanos;
    }

    /// Returns the configured new-order freeze window in nanoseconds.
    ///
    /// @return new-order freeze window (0 = gate disabled)
    public long getNewOrderFreezeNanos() {
        return newOrderFreezeNanos;
    }

    /// Returns the configured cancel freeze window in nanoseconds.
    ///
    /// @return cancel freeze window (0 = gate disabled)
    public long getCancelFreezeNanos() {
        return cancelFreezeNanos;
    }

    /// Returns the upcoming auction-uncross deadline in monotonic-clock nanoseconds,
    /// or `0` when no deadline is in effect.
    ///
    /// @return deadline nanos, or 0
    public long getAuctionUncrossDeadlineNanos() {
        return auctionUncrossDeadlineNanos;
    }

    /// Returns `true` when a new-order freeze is currently in effect.
    ///
    /// Always returns `true` during an auction `UNCROSSING` sub-phase. During
    /// `COLLECTING`, returns `true` only when `newOrderFreezeNanos > 0` and
    /// the remaining time-to-deadline is `<= newOrderFreezeNanos`. All other
    /// states return `false` (the existing `isBookFrozen` HALTED/SUSPENDED
    /// gate handles operator-driven freezes separately).
    ///
    /// Allocation discipline: pure primitive comparison; no per-call
    /// allocation. See F-035 Rule FRZ-1.
    ///
    /// @param nowNanos current monotonic-clock reading
    /// @return `true` if a new-order rejection should be issued
    public boolean isNewOrderFrozen(final long nowNanos) {
        AuctionSubPhase sp = subPhase;
        if (sp == AuctionSubPhase.UNCROSSING) {
            return true;
        }
        if (sp != AuctionSubPhase.COLLECTING) {
            return false;
        }
        if (newOrderFreezeNanos == 0L) {
            return false;
        }
        return (auctionUncrossDeadlineNanos - nowNanos) <= newOrderFreezeNanos;
    }

    /// Returns `true` when a cancel freeze is currently in effect. Symmetric
    /// to `isNewOrderFrozen`. See F-035 Rule FRZ-2.
    ///
    /// @param nowNanos current monotonic-clock reading
    /// @return `true` if a cancel-reject should be issued
    public boolean isCancelFrozen(final long nowNanos) {
        AuctionSubPhase sp = subPhase;
        if (sp == AuctionSubPhase.UNCROSSING) {
            return true;
        }
        if (sp != AuctionSubPhase.COLLECTING) {
            return false;
        }
        if (cancelFreezeNanos == 0L) {
            return false;
        }
        return (auctionUncrossDeadlineNanos - nowNanos) <= cancelFreezeNanos;
    }

    /// T-0219 — Returns why a cancel request is refused right now, or [RefusalReason#NONE]:
    /// the book is uncrossing, or the instrument is inside the cancel-freeze window.
    ///
    /// @param nowNanos current monotonic-clock reading
    /// @return the refusal reason, or `NONE` if a cancel is admitted
    public RefusalReason cancelRefusal(final long nowNanos) {
        if (!isCancelFrozen(nowNanos)) {
            return RefusalReason.NONE;
        }
        return subPhase == AuctionSubPhase.UNCROSSING ? RefusalReason.UNCROSSING : RefusalReason.AUCTION_FREEZE;
    }

    /// T-0219 — Returns why a cancel/replace is refused in the current trading state, or
    /// [RefusalReason#NONE]. With cancel/replace gating off (venue-wide setting) a replace is
    /// admitted in every state, as before T-0219. With it on, a replace is refused wherever a
    /// new order is: while the book uncrosses, inside either auction freeze window, and while
    /// the instrument is halted or suspended.
    ///
    /// @param nowNanos current monotonic-clock reading
    /// @return the refusal reason, or `NONE` if a cancel/replace is admitted
    public RefusalReason cancelReplaceRefusal(final long nowNanos) {
        if (!cancelReplaceGated) {
            return RefusalReason.NONE;
        }
        if (subPhase == AuctionSubPhase.UNCROSSING && isAuctionState()) {
            return RefusalReason.UNCROSSING;
        }
        if (isNewOrderFrozen(nowNanos) || isCancelFrozen(nowNanos)) {
            return subPhase == AuctionSubPhase.UNCROSSING
                    ? RefusalReason.UNCROSSING : RefusalReason.AUCTION_FREEZE;
        }
        if (state == TradingState.HALTED || state == TradingState.SUSPENDED) {
            return RefusalReason.TRADING_STATE;
        }
        return RefusalReason.NONE;
    }

    /// Returns whether cancel/replace gating is on (T-0219).
    ///
    /// @return `true` if a cancel/replace is refused in the states that gate a new order
    public boolean isCancelReplaceGated() {
        return cancelReplaceGated;
    }

    /// Returns `true` if the book is frozen (no new orders accepted).
    ///
    /// @return `true` if book is frozen
    public boolean isBookFrozen() {
        return state == TradingState.HALTED || state == TradingState.SUSPENDED
            || (isAuctionState() && subPhase == AuctionSubPhase.UNCROSSING);
    }

    /// Returns `true` if the current state is an auction state.
    ///
    /// @return `true` if in an auction phase
    public boolean isAuctionState() {
        return state == TradingState.OPENING_AUCTION
            || state == TradingState.INTRADAY_AUCTION
            || state == TradingState.CLOSING_AUCTION;
    }

    // -------------------------------------------------------------------------
    // Legal transition table
    // -------------------------------------------------------------------------

    /// Whether the transition table allows a move from `from` to `to` (Feature 016 Rule PH-1). A
    /// move to the same state is always allowed.
    ///
    /// @param from the state moved from
    /// @param to the state moved to
    /// @return `true` if the table has the transition
    public static boolean isLegalTransition(final TradingState from, final TradingState to) {
        if (from == to) {
            return true;
        }
        return Objects.requireNonNull(LEGAL_TRANSITIONS.get(from)).contains(to);
    }

    private static EnumMap<TradingState, EnumSet<TradingState>> legalTransitions() {
        EnumMap<TradingState, EnumSet<TradingState>> table = new EnumMap<>(TradingState.class);
        allow(table, TradingState.CLOSED, TradingState.PRE_OPEN, TradingState.POST_CLOSE);
        allow(table, TradingState.PRE_OPEN, TradingState.OPENING_AUCTION, TradingState.CONTINUOUS,
                TradingState.HALTED, TradingState.SUSPENDED);
        allow(table, TradingState.OPENING_AUCTION, TradingState.CONTINUOUS, TradingState.HALTED,
                TradingState.SUSPENDED);
        allow(table, TradingState.CONTINUOUS, TradingState.INTRADAY_AUCTION, TradingState.PRE_CLOSE,
                TradingState.CLOSING_AUCTION, TradingState.HALTED, TradingState.SUSPENDED, TradingState.CLOSED);
        allow(table, TradingState.INTRADAY_AUCTION, TradingState.CONTINUOUS, TradingState.HALTED,
                TradingState.SUSPENDED);
        allow(table, TradingState.PRE_CLOSE, TradingState.CLOSING_AUCTION, TradingState.HALTED,
                TradingState.SUSPENDED);
        allow(table, TradingState.CLOSING_AUCTION, TradingState.POST_CLOSE, TradingState.CLOSED,
                TradingState.HALTED, TradingState.SUSPENDED);
        allow(table, TradingState.POST_CLOSE, TradingState.CLOSED);
        allow(table, TradingState.HALTED, TradingState.CONTINUOUS, TradingState.OPENING_AUCTION,
                TradingState.INTRADAY_AUCTION, TradingState.SUSPENDED);
        allow(table, TradingState.SUSPENDED, TradingState.CONTINUOUS, TradingState.HALTED);
        return table;
    }

    private static void allow(final EnumMap<TradingState, EnumSet<TradingState>> table, final TradingState from,
                              final TradingState first, final TradingState... rest) {
        table.put(from, EnumSet.of(first, rest));
    }
}
