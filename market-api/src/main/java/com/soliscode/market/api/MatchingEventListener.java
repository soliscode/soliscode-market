/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Listener invoked by the matching-layer fan-out broker for every
/// matching event (`BookDelta`, `BookChanged`, plus the rarer
/// `Trade`, `SecurityState`, `SystemEvent` notifications).
///
/// **Threading (T-0143 / ADR-033).** Listeners run on the broker's
/// calling thread — the MD event pump thread in primary roles, or the
/// standby relay-drain thread (Topology B/C standby). Listeners never
/// run on the matching-dispatch thread: the matching thread only
/// claims, populates, and enqueues pooled event envelopes
/// (`MdEventChannel`). Implementations should still avoid allocation
/// and unbounded blocking — a slow listener now delays market-data
/// propagation rather than matching, but the pump is shared by every
/// listener.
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

    /// T-0511 (ADR 054): the log incarnation of a matching shard, told before the shard's first
    /// trade and again when it changes (a fork of a restored log), in order with the shard's trades.
    /// A trade's id is its log incarnation and its number, and the number names its shard
    /// ([VenueIds#shardOfTrade]): a listener that publishes trade ids keeps the incarnation of each
    /// shard and writes it with each trade ([VenueIds#tradeId]). Never told where trades do not come
    /// from the matching cluster: their ids are their numbers.
    ///
    /// @param shard           the matching shard
    /// @param logIncarnation  the incarnation of its log
    default void onLogIncarnation(final int shard, final long logIncarnation) {
        // default no-op
    }

    /// T-0307 (Feature 011 Rule MD-1, ADR 049): an RFQ trade, for the trade print and last trade.
    /// Separate from [#onTrade] so that a listener tells the mechanism apart and an RFQ trade never
    /// reaches the order book's consumers (stop triggers, MD-3). Nothing of the quotes or the
    /// dealer is given (MD-2).
    ///
    /// @param instrumentId    the instrument that traded
    /// @param tradeId         the RFQ trade id (the same on both legs' ExecutionReports)
    /// @param price           execution price (`PriceScale`)
    /// @param quantity        executed quantity
    /// @param aggressorIsBuy  `true` if the requester bought (it takes the dealer's quote)
    /// @param executionTimeNanos venue-side execution timestamp
    default void onRfqTrade(final int instrumentId,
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
