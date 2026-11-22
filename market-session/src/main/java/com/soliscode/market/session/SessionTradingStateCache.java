/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.RealTime;
import com.soliscode.market.api.TradingState;

/// Cross-session-readable cache of per-instrument trading state (phase and circuit breaker status).
///
/// Written by `TradingScheduler` and operator commands; read by
/// `PreTradeValidator` step 3 to reject orders for halted/suspended instruments.
///
/// As of Feature 035 (T1-6, TD-21) the cached value per instrument is a
/// [PhaseSnapshot] which carries the [TradingState], the
/// [AuctionSubPhase], and the auction-uncross deadline timestamp in
/// nanoseconds. The legacy `getState(int)` accessor remains available as
/// a thin wrapper returning [PhaseSnapshot#state].
///
/// Thread safety: thread-safe (`ConcurrentHashMap`).
public final class SessionTradingStateCache {

    /// Default snapshot returned by [#getState(int)] /
    /// [#snapshot(int)] when no `PhaseSnapshot` has yet been published
    /// for an instrument.
    private static final PhaseSnapshot DEFAULT_SNAPSHOT = new PhaseSnapshot(
            TradingState.CLOSED, AuctionSubPhase.NONE, 0L, 0L);

    private final ConcurrentHashMap<Integer, PhaseSnapshot> stateMap = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, Boolean> circuitBreakers = new ConcurrentHashMap<>();
    /// T-0190: per instrument, the highest admin transition token whose `PHASE_CHANGE` has been
    /// applied (see [#awaitTransitionToken]).
    private final ConcurrentHashMap<Integer, Long> transitionTokens = new ConcurrentHashMap<>();
    private final AtomicLong nextToken = new AtomicLong();
    private volatile boolean phaseChangeFeed;

    /// T-0035 transition listener registry. Fired from `setState` and
    /// `updateFromPhaseChange` (when the state or sub-phase changes) after the cache write completes. Used by
    /// `SecurityStatusBroadcaster` to fan-out `35=f` to logged-in FIX
    /// sessions on every state transition.
    private final CopyOnWriteArrayList<TransitionListener> listeners = new CopyOnWriteArrayList<>();

    /// Creates an empty trading state cache.
    public SessionTradingStateCache() {}

    /// Registers a [TransitionListener] called after every cache write
    /// (`setState`, `updateFromPhaseChange`). T-0035 — drives
    /// `SecurityStatusBroadcaster.onTransition`.
    ///
    /// @param listener the listener to register
    public void addTransitionListener(final TransitionListener listener) {
        listeners.add(listener);
    }

    /// Test-only: returns the count of registered transition listeners.
    ///
    /// @return number of listeners
    public int transitionListenerCount() {
        return listeners.size();
    }

    /// Updates the trading state for the given instrument while
    /// preserving the existing [AuctionSubPhase] and uncross deadline.
    /// Called from TradingScheduler or operator admin command threads.
    ///
    /// @param instrumentId the instrument identifier
    /// @param state the new trading state
    public void setState(final int instrumentId, final TradingState state) {
        final long nanos = System.nanoTime();
        stateMap.compute(instrumentId, (id, prev) -> {
            if (prev == null) {
                return new PhaseSnapshot(state, AuctionSubPhase.NONE, 0L, nanos);
            }
            return new PhaseSnapshot(state, prev.subPhase(),
                    prev.auctionUncrossDeadlineNanos(), nanos);
        });
        fireTransition(instrumentId, state, 0, nanos);
    }

    /// Returns the current trading state for the given instrument,
    /// or `TradingState.CLOSED` if not yet set.
    ///
    /// @param instrumentId the instrument identifier
    /// @return the current trading state
    public TradingState getState(final int instrumentId) {
        return stateMap.getOrDefault(instrumentId, DEFAULT_SNAPSHOT).state();
    }

    /// Returns the most recent phase snapshot for the given
    /// instrument, or a default `(CLOSED, NONE, 0L, 0L)` snapshot if
    /// no snapshot has been published yet.
    ///
    /// @param instrumentId the instrument identifier
    /// @return the phase snapshot
    public PhaseSnapshot snapshot(final int instrumentId) {
        return stateMap.getOrDefault(instrumentId, DEFAULT_SNAPSHOT);
    }

    /// Returns the auction sub-phase for the given instrument, or
    /// [AuctionSubPhase#NONE] if no snapshot has been published yet.
    ///
    /// @param instrumentId the instrument identifier
    /// @return the auction sub-phase
    public AuctionSubPhase getSubPhase(final int instrumentId) {
        return stateMap.getOrDefault(instrumentId, DEFAULT_SNAPSHOT).subPhase();
    }

    /// Returns the auction-uncross deadline timestamp in nanoseconds
    /// for the given instrument, or `0` if no snapshot has been
    /// published yet.
    ///
    /// @param instrumentId the instrument identifier
    /// @return the auction-uncross deadline in nanoseconds
    public long getAuctionUncrossDeadlineNanos(final int instrumentId) {
        return stateMap.getOrDefault(instrumentId, DEFAULT_SNAPSHOT)
                .auctionUncrossDeadlineNanos();
    }

    /// Updates the cache from a `PHASE_CHANGE` event delivered by the
    /// matching layer. Atomically replaces the snapshot for the
    /// instrument with the supplied values.
    ///
    /// @param instrumentId the instrument identifier
    /// @param state the new trading state
    /// @param subPhase the new auction sub-phase
    /// @param auctionUncrossDeadlineNanos the auction-uncross deadline
    ///        in nanoseconds (0 if not in an auction)
    /// @param transitionNanos the wall-clock nanosecond timestamp of
    ///        the transition (used as `updatedNanos` on the snapshot)
    public void updateFromPhaseChange(final int instrumentId, final TradingState state,
                                       final AuctionSubPhase subPhase,
                                       final long auctionUncrossDeadlineNanos,
                                       final long transitionNanos) {
        PhaseSnapshot previous = stateMap.put(instrumentId, new PhaseSnapshot(state, subPhase,
                auctionUncrossDeadlineNanos, transitionNanos));
        // T-0206: the matching layer re-announces every instrument's state when it starts; a
        // PHASE_CHANGE that changes nothing is not a transition (no 35=f fan-out).
        if (previous != null && previous.state() == state && previous.subPhase() == subPhase) {
            return;
        }
        fireTransition(instrumentId, state, 0, transitionNanos);
    }

    /// T-0190: marks this cache as fed by the matching layer's `PHASE_CHANGE` stream (the session
    /// outbound-event poller). Only then can [#awaitTransitionToken] succeed.
    public void attachPhaseChangeFeed() {
        phaseChangeFeed = true;
    }

    /// Whether a `PHASE_CHANGE` feed updates this cache.
    ///
    /// @return `true` once [#attachPhaseChangeFeed] has been called
    public boolean hasPhaseChangeFeed() {
        return phaseChangeFeed;
    }

    /// T-0255: the token for the next transition that will be waited for. Tokens increase, and
    /// are never below the clock in microseconds-of-millisecond units (`millis * 1000`), so the
    /// tokens of two senders (an admin command and the trading scheduler, in one process or two)
    /// are ordered by when they were taken.
    ///
    /// @return a positive token, larger than every one this cache has given
    public long nextTransitionToken() {
        return nextToken.updateAndGet(previous -> Math.max(previous + 1, RealTime.millis() * 1_000L));
    }

    /// T-0190: records that the `PHASE_CHANGE` for the admin transition tagged `token` has been
    /// applied for `instrumentId`. Called by the feed after [#updateFromPhaseChange].
    ///
    /// @param instrumentId the instrument
    /// @param token the transition token (positive, increasing)
    public void recordTransitionToken(final int instrumentId, final long token) {
        transitionTokens.merge(instrumentId, token, Math::max);
    }

    /// T-0190: waits until the `PHASE_CHANGE` for the admin transition tagged `token` has been
    /// applied for `instrumentId`. `PHASE_CHANGE`s arrive in matching order, so once it has been,
    /// every earlier one has too, and none can later overwrite the state the transition set.
    ///
    /// @param instrumentId the instrument
    /// @param token the transition token
    /// @param timeout how long to wait
    /// @return `true` if applied within `timeout`
    public boolean awaitTransitionToken(final int instrumentId, final long token, final Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (transitionTokens.getOrDefault(instrumentId, 0L) < token) {
            if (System.nanoTime() - deadline >= 0) {
                return false;
            }
            LockSupport.parkNanos(TimeUnit.MICROSECONDS.toNanos(100));
        }
        return true;
    }

    private void fireTransition(final int instrumentId, final TradingState state,
                                final int reasonCode, final long eventTimeNanos) {
        for (final TransitionListener listener : listeners) {
            listener.onTransition(instrumentId, state, reasonCode, eventTimeNanos);
        }
    }

    /// Sets the circuit breaker status for the given instrument.
    ///
    /// @param instrumentId the instrument identifier
    /// @param triggered `true` if the breaker is triggered
    public void setCircuitBreaker(final int instrumentId, final boolean triggered) {
        circuitBreakers.put(instrumentId, triggered);
    }

    /// Returns `true` if the circuit breaker is triggered for the
    /// given instrument.
    ///
    /// @param instrumentId the instrument identifier
    /// @return `true` if triggered
    public boolean isCircuitBreakerTriggered(final int instrumentId) {
        return Boolean.TRUE.equals(circuitBreakers.get(instrumentId));
    }

    /// Immutable snapshot of an instrument's session-visible phase.
    ///
    /// @param state the current `TradingState`
    /// @param subPhase the current `AuctionSubPhase`
    ///        (`NONE` when not in an auction)
    /// @param auctionUncrossDeadlineNanos absolute nanosecond timestamp
    ///        at which the current auction is scheduled to uncross;
    ///        `0` when not in an auction
    /// @param updatedNanos absolute nanosecond timestamp of the last
    ///        update to this snapshot
    public record PhaseSnapshot(
            TradingState state,
            AuctionSubPhase subPhase,
            long auctionUncrossDeadlineNanos,
            long updatedNanos
    ) {}

    /// T-0035 — listener fired after every cache state-transition write.
    /// Drives `SecurityStatusBroadcaster` and any other component that
    /// needs to observe per-instrument trading-state changes.
    @FunctionalInterface
    public interface TransitionListener {
        /// Called after the cache atomic write completes.
        ///
        /// @param instrumentId   the instrument whose state changed
        /// @param newState       the new trading state
        /// @param reasonCode     `327 HaltReasonInt` code; `0` if none
        /// @param eventTimeNanos venue-side timestamp of the transition
        void onTransition(int instrumentId, TradingState newState,
                          int reasonCode, long eventTimeNanos);
    }
}
