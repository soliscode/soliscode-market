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
    /// Acknowledgement from matching layer after kill switch (Feature 020).
    KILL_SWITCH_ACK(6),
    /// T-0247 (Feature 029 Rule EOD-2): the end of a business day in the matching event stream, one
    /// per `EOD_CUT` command. `fillPrice` is the business date (`yyyymmdd`), `eventSeqNo` and
    /// `leavesQuantity` the command's sequence number; `orderId` is 0. Every event before it on its
    /// shard belongs to that day or an earlier one, every event after it to a later one.
    EOD_CUT(7),
    /// T-0323: an instrument's best bid and best ask after a command that changed either, and once
    /// when matching starts or takes over. `orderId` is the instrument id, `fillPrice` the best bid
    /// and `fillQuantity` the best ask (fixed-point, `PriceScale`), each 0 when that side of the
    /// book is empty. The session layer keeps them for its pre-trade checks (a market order's
    /// notional, price bands against the opposite side, peg availability, cancel-if-not-best).
    BEST_PRICES(8);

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
    /// `KILL_SWITCH_ACK`, `PRICE_REFERENCE`, `EOD_CUT`, `BEST_PRICES`, the recovery fence — whose
    /// `orderId` / `execType` fields carry other data. `0` is accepted as an unset legacy value.
    ///
    /// @param eventType the event's type discriminator
    /// @return `true` for execution reports
    public static boolean isExecutionReport(final int eventType) {
        return eventType == EXEC_REPORT.wireValue || eventType == 0;
    }
}
