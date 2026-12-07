/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Discriminator for MatchingEvent subtypes. The byte-0 field in the MatchingEvent SBE payload
/// is named `eventType`. The SBE message envelope uses a separate `templateId` value;
/// `eventType` is the payload-level discriminator used by application code.
public enum EventType {
    /// Execution report (new, fill, cancel, reject, replace, expire).
    EXEC_REPORT(1),
    /// Book-changed depth snapshot for market data.
    BOOK_CHANGED(2),
    /// Price reference update (e.g. auction reference price).
    PRICE_REFERENCE(3),
    /// Bust or correction event (Feature 022).
    BUST_CORRECTION(4),
    /// Instrument or market phase transition notification (Feature 016).
    PHASE_CHANGE(5),
    /// Acknowledgement from matching layer after kill switch (Feature 020), one per sequenced
    /// `KILL_SWITCH_*` or `KILL_SWITCH_RELEASE` command and shard (T-0190). Not on a matching
    /// cluster it goes to the event log only; on a cluster it is a record of the shard's output,
    /// with session 0, so that every gateway reads it (T-0587, ADR 059). Fields: `orderId` the
    /// target id (session, firm or account), `execType` the [KillSwitchScope] wire value,
    /// `fillPrice` 1 for a block (a kill switch) and 0 for a release, `leavesQuantity` the
    /// command's sequence number, `fillId` (T-0523) the venue command id; `clOrdId` is empty.
    KILL_SWITCH_ACK(6),
    /// T-0523 (ADR 061, section 2): a shard's answer to a [CommandType#CLOSE_DAY], one per command and
    /// shard, whatever the shard did; with session 0 on a matching cluster. Its fields are those of
    /// [DayClose]: `fillPrice` the command's date, `cumulativeQuantity` the shard's closed date before
    /// it, `fillQuantity` after it, `execType` the outcome, `fillId` the venue command id,
    /// `receiptTimestampNs` the shard's starting point, `orderId` its first close date, `instrumentId` the
    /// shard's id, `side` 1 if the command was a start (so a replica rebuilds it as one),
    /// `leavesQuantity` and `eventSeqNo` the command's sequence number. Only the outcome
    /// [DayClose#CLOSED] ends a day for a reader ([DayClose#endsDay]).
    DAY_CLOSED(7),
    /// T-0323: an instrument's best bid and best ask after a command that changed either, and once
    /// when matching starts or takes over. `orderId` is the instrument id, `fillPrice` the best bid
    /// and `fillQuantity` the best ask (fixed-point, `PriceScale`), each 0 when that side of the
    /// book is empty. The session layer keeps them for its pre-trade checks (a market order's
    /// notional, price bands against the opposite side, peg availability, cancel-if-not-best).
    BEST_PRICES(8),
    /// T-0587 (ADR 059, section 3): the acknowledgement of a [CommandType#BREACH_LEVEL], one per
    /// command and shard, on the same path as [#KILL_SWITCH_ACK] (the event log only, or the
    /// output with session 0 on a matching cluster). It echoes the command's values:
    ///
    ///   - `orderId`: the firm id
    ///   - `execType`: the limit, a [BreachLimit] wire value
    ///   - `fillPrice`: the limit's action, a [BreachAction] wire value
    ///   - `fillQuantity`: the limit's bit set
    ///   - `leavesQuantity`: the command's sequence number
    ///   - `cumulativeQuantity`: the throttle's gap in nanoseconds (0 if none)
    ///   - `receiptTimestampNs`: the highest limit under which an active `operator` level was set
    ///   - `fillId`: the digest of the list the bits index
    ///   - `executionTimestampNs`: T-0588 (ADR 060, section 4): the command's `orderId`, the shard-0
    ///     record number of the last [#BREACH_RELEASE_ACK] its decider has applied for the firm and
    ///     limit (0 if none); not a time
    ///
    /// `eventSeqNo` is 0 (it is the duplicate filter's key), and `clOrdId` is empty.
    BREACH_LEVEL_ACK(9),
    /// T-0588 (ADR 060, section 4): the echo of a [CommandType#BREACH_RELEASE], on a matching
    /// cluster only, as an output record with session 0: `orderId` the firm id, `execType` the
    /// limit (a [BreachLimit] wire value), `leavesQuantity` the command's sequence number. Its own
    /// record number names the release. `eventSeqNo` is 0, and `clOrdId` is empty.
    BREACH_RELEASE_ACK(10),
    /// T-0523 (ADR 061, section 1): on a matching cluster, the echo of a venue-wide
    /// [CommandType#STATE_TRANSITION] (instrument −1), once per command and shard after every
    /// instrument has applied it, as an output record with session 0: `execType` the target state
    /// (a [TradingState] wire value), `fillQuantity` the command's `displayQuantity` (the sub-phase
    /// plus one), `fillPrice` its `minQuantity` (the marker), `fillId` the venue command id,
    /// `leavesQuantity` the command's sequence number. `eventSeqNo` is 0, and `clOrdId` is empty.
    STATE_ACK(11);

    private final int wireValue;

    EventType(final int wireValueArg) {
        this.wireValue = wireValueArg;
    }

    /// Returns the SBE wire value for this event type.
    ///
    /// @return the wire value
    public int wireValue() {
        return wireValue;
    }

    /// Returns whether an event-log / matching-event `eventType` is an execution report: an order
    /// ack, fill, cancel, reject, replace, expire, bust or correction (T-0190). Readers that act on
    /// orders (session catch-up, audit) must skip every other type — `PHASE_CHANGE`,
    /// `KILL_SWITCH_ACK`, `BREACH_LEVEL_ACK`, `BREACH_RELEASE_ACK`, `PRICE_REFERENCE`, `DAY_CLOSED`,
    /// `STATE_ACK`, `BEST_PRICES`, the
    /// recovery fence — whose `orderId` / `execType` fields carry other data. `0` is accepted as an unset legacy value.
    ///
    /// @param eventType the event's type discriminator
    /// @return `true` for execution reports
    public static boolean isExecutionReport(final int eventType) {
        return eventType == EXEC_REPORT.wireValue || eventType == 0;
    }
}
