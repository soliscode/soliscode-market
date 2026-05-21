package com.soliscode.market.api;

/// Listener invoked by the matching-layer fan-out broker for every
/// matching event (`BookDelta`, `BookChanged`, plus the rarer
/// `Trade`, `SecurityState`, `SystemEvent` notifications).
///
/// **Threading.** Listeners run on the broker's calling thread —
/// either the matching dispatch thread (Topology A) or the standby
/// relay-drain thread (Topology B/C). Implementations MUST be
/// allocation-free on the hot path and MUST NOT block. Any work that
/// allocates or blocks (transport publish, log write, FIX send) is
/// off-loaded by the listener itself onto its own thread.
///
/// **Event lifetime.** Each callback receives flyweight references
/// that are valid only for the duration of the call. Implementations
/// that need to retain data extract field values immediately.
///
/// **Method defaults.** All five callbacks default to no-ops so that
/// listeners only override the events they care about (e.g.,
/// `DepthCacheStore` overrides `onBookDelta` / `onBookChanged`;
/// `MdFixAcceptorBridge` overrides the same two; future Trade /
/// SecurityState / SystemEvent subscribers override their slot only).
public interface MatchingEventListener {

    /// Called after the matching layer has produced a book-delta event.
    /// `delta.instrumentId()` is equal to `instrumentId`; the explicit
    /// primitive is provided to keep callers wire-compatible with the
    /// standby relay-drain path, which has the instrumentId in hand
    /// before fully decoding the flyweight body.
    ///
    /// @param instrumentId the affected instrument
    /// @param delta        the matching-layer delta (flyweight, call-scoped)
    default void onBookDelta(final int instrumentId, final BookDelta delta) {
        // default no-op
    }

    /// Called after the matching layer has produced a book-snapshot event.
    ///
    /// @param instrumentId the affected instrument
    /// @param book         the matching-layer snapshot (flyweight, call-scoped)
    default void onBookChanged(final int instrumentId, final BookChanged book) {
        // default no-op
    }

    /// Notification of a continuous-trading fill. Primitive parameter
    /// list rather than a record so the matching → listener boundary
    /// stays allocation-free.
    ///
    /// @param instrumentId    the instrument that traded
    /// @param tradeId         venue-unique trade identifier
    /// @param price           execution price (fixed-point × 10,000)
    /// @param quantity        executed quantity
    /// @param aggressorIsBuy  `true` if the buy side was the aggressor
    /// @param executionTimeNanos venue-side execution timestamp
    default void onTrade(final int instrumentId,
                         final long tradeId,
                         final long price,
                         final long quantity,
                         final boolean aggressorIsBuy,
                         final long executionTimeNanos) {
        // default no-op
    }

    /// Notification that an instrument's `TradingState` has transitioned.
    ///
    /// @param instrumentId    the affected instrument
    /// @param state           the new trading state
    /// @param reasonCode      operator-supplied or system-derived reason code; `0` if none
    /// @param eventTimeNanos  venue-side timestamp of the transition
    default void onSecurityState(final int instrumentId,
                                 final TradingState state,
                                 final int reasonCode,
                                 final long eventTimeNanos) {
        // default no-op
    }

    /// Notification of a venue-wide event (session start/end, market
    /// open/close, market-state change). Event-code semantics follow
    /// the SBE `SystemEventCode` enum: `1=SESSION_START, 2=SESSION_END,
    /// 3=MARKET_OPEN, 4=MARKET_CLOSE, 5=MARKET_STATE_CHANGE`.
    ///
    /// @param eventCode       the system-event code
    /// @param eventTimeNanos  venue-side timestamp of the event
    default void onSystemEvent(final int eventCode, final long eventTimeNanos) {
        // default no-op
    }
}
