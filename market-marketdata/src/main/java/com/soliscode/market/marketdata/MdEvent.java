/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.TradingState;

/// Pooled, mutable envelope carrying one matching event across the
/// matching-dispatch → MD-event-pump thread boundary (ADR-033 / T-0143).
///
/// One envelope describes exactly one of the five `MatchingEventListener`
/// event types, discriminated by [#type()]:
///
///   - [#TYPE_BOOK_CHANGED] / [#TYPE_BOOK_DELTA] — [#ref()] holds the
///     pooled matching-layer buffer (`BookChangedBuffer` /
///     `MutableBookDelta`) by **ownership transfer**: once the envelope is
///     enqueued the matching thread never touches the buffer again; the
///     pump returns it to its pool after fan-out.
///   - [#TYPE_TRADE] — `v1=tradeId, v2=price, v3=quantity,
///     v4=executionTimeNanos, flag=aggressorIsBuy`.
///   - [#TYPE_SECURITY_STATE] — [#state()] holds the new `TradingState`,
///     `i1=reasonCode, v2=eventTimeNanos`.
///   - [#TYPE_SYSTEM_EVENT] — `i1=eventCode, v2=eventTimeNanos`.
///
/// Thread safety: an envelope is owned by exactly one thread at a time —
/// the matching thread between claim and enqueue, the pump thread between
/// dequeue and release. The free-list crossing is the synchronisation
/// point (same pattern as `BookChangedBufferPool`).
public final class MdEvent {

    /// Event type: full book snapshot ([#ref()] = `BookChanged`).
    public static final byte TYPE_BOOK_CHANGED = 1;
    /// Event type: incremental book delta ([#ref()] = `BookDelta`).
    public static final byte TYPE_BOOK_DELTA = 2;
    /// Event type: continuous-trading fill (primitive fields).
    public static final byte TYPE_TRADE = 3;
    /// Event type: trading-state transition (primitive fields + [#state()]).
    public static final byte TYPE_SECURITY_STATE = 4;
    /// Event type: venue-wide system event (primitive fields).
    public static final byte TYPE_SYSTEM_EVENT = 5;

    private byte type;
    private @Nullable Object ref;
    private @Nullable TradingState state;
    private int instrumentId;
    private int i1;
    private long v1;
    private long v2;
    private long v3;
    private long v4;
    private boolean flag;

    /// Package-private: envelopes are created by [MdEventChannel] only.
    MdEvent() { }

    /// Populates this envelope as a book-snapshot transfer.
    ///
    /// @param instrumentIdArg the affected instrument
    /// @param bufferRef       the pooled snapshot buffer (ownership transfers)
    void setBookChanged(final int instrumentIdArg, final Object bufferRef) {
        this.type = TYPE_BOOK_CHANGED;
        this.instrumentId = instrumentIdArg;
        this.ref = bufferRef;
    }

    /// Populates this envelope as a book-delta transfer.
    ///
    /// @param instrumentIdArg the affected instrument
    /// @param bufferRef       the pooled delta buffer (ownership transfers)
    void setBookDelta(final int instrumentIdArg, final Object bufferRef) {
        this.type = TYPE_BOOK_DELTA;
        this.instrumentId = instrumentIdArg;
        this.ref = bufferRef;
    }

    /// Populates this envelope as a trade notification.
    ///
    /// @param instrumentIdArg     the instrument that traded
    /// @param tradeId             venue-unique trade identifier
    /// @param price               execution price (fixed-point × 10,000)
    /// @param quantity            executed quantity
    /// @param aggressorIsBuy      `true` if the buy side was the aggressor
    /// @param executionTimeNanos  venue-side execution timestamp
    void setTrade(final int instrumentIdArg, final long tradeId, final long price,
                  final long quantity, final boolean aggressorIsBuy,
                  final long executionTimeNanos) {
        this.type = TYPE_TRADE;
        this.instrumentId = instrumentIdArg;
        this.v1 = tradeId;
        this.v2 = price;
        this.v3 = quantity;
        this.v4 = executionTimeNanos;
        this.flag = aggressorIsBuy;
    }

    /// Populates this envelope as a trading-state transition.
    ///
    /// @param instrumentIdArg the affected instrument
    /// @param stateArg        the new trading state
    /// @param reasonCode      operator/system reason code; `0` if none
    /// @param eventTimeNanos  venue-side timestamp of the transition
    void setSecurityState(final int instrumentIdArg, final TradingState stateArg,
                          final int reasonCode, final long eventTimeNanos) {
        this.type = TYPE_SECURITY_STATE;
        this.instrumentId = instrumentIdArg;
        this.state = stateArg;
        this.i1 = reasonCode;
        this.v2 = eventTimeNanos;
    }

    /// Populates this envelope as a venue-wide system event.
    ///
    /// @param eventCode      the system-event code
    /// @param eventTimeNanos venue-side timestamp of the event
    void setSystemEvent(final int eventCode, final long eventTimeNanos) {
        this.type = TYPE_SYSTEM_EVENT;
        this.i1 = eventCode;
        this.v2 = eventTimeNanos;
    }

    /// Clears the reference slots so a pooled envelope does not pin
    /// buffers (called by the channel on release).
    void clear() {
        this.ref = null;
        this.state = null;
    }

    /// Returns the event-type discriminator (one of the `TYPE_*` constants).
    ///
    /// @return the event-type discriminator
    public byte type() {
        return type;
    }

    /// Returns the transferred buffer for book events; null otherwise.
    ///
    /// @return the transferred book-event buffer, or null
    public @Nullable Object ref() {
        return ref;
    }

    /// Returns the new trading state for [#TYPE_SECURITY_STATE]; null otherwise.
    ///
    /// @return the new trading state, or null for non-state events
    public @Nullable TradingState state() {
        return state;
    }

    /// Returns the affected instrument (`0` for venue-wide events).
    ///
    /// @return the affected instrument id, or `0` for venue-wide events
    public int instrumentId() {
        return instrumentId;
    }

    /// Returns the reason code ([#TYPE_SECURITY_STATE]) or event code
    /// ([#TYPE_SYSTEM_EVENT]).
    ///
    /// @return the reason code or event code, depending on event type
    public int i1() {
        return i1;
    }

    /// Returns `tradeId` for trades.
    ///
    /// @return the trade id for trade events
    public long v1() {
        return v1;
    }

    /// Returns `price` for trades; `eventTimeNanos` for state/system events.
    ///
    /// @return the trade price, or the event timestamp for state/system events
    public long v2() {
        return v2;
    }

    /// Returns `quantity` for trades.
    ///
    /// @return the trade quantity for trade events
    public long v3() {
        return v3;
    }

    /// Returns `executionTimeNanos` for trades.
    ///
    /// @return the execution timestamp in nanoseconds for trade events
    public long v4() {
        return v4;
    }

    /// Returns `aggressorIsBuy` for trades.
    ///
    /// @return true if the aggressing order was a buy, for trade events
    public boolean flag() {
        return flag;
    }
}
