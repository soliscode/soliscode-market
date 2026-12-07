/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import com.soliscode.market.api.DayClose;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingEvent;

/// Reads, in order, the matching events that settlement counts (T-0246): each fill, bust and
/// correction of one side of a trade, joined with the account, instrument and side of its order.
///
/// A matching event names an order and nothing else about it; the session layer's order context
/// supplies the rest. The two implementations differ in where the events come from: the matching
/// event log ([SettlementEventLog]) or the events as the session layer receives them
/// ([InProcessSettlementCapture]).
///
/// Thread safety: not thread-safe; a reader is used by the thread that opened it.
interface SettlementRecordReader extends AutoCloseable {

    /// Not a record settlement counts.
    int NONE = 0;
    /// One side of a trade.
    int FILL = 1;
    /// One side of a trade that was busted.
    int BUST = 2;
    /// One side of a trade that was corrected: the price and quantity are the corrected ones.
    int CORRECTION = 3;
    /// The end of business dates: a matching shard's `DAY_CLOSED` that closed (T-0523, ADR 061), or an
    /// RFQ `EOD_CUT` marker. [#price] is the last date it ends (`yyyymmdd`), [#quantity] the date before
    /// the first it ends ([#ANY_EARLIER] for an RFQ marker, which ends every date up to its own; 0 for a
    /// shard's first close, which ends its own date alone), [#fillId] its command's sequence number, and
    /// [#instrumentId] the shard that wrote it (0 off a cluster and for an RFQ marker); it has no order.
    /// [#covers] says whether it ends a date.
    int CUT = 4;
    /// [#quantity] of an RFQ marker's cut: it ends every unsettled date up to its own (ADR 061, section 6).
    long ANY_EARLIER = -1L;

    /// Moves to the next record.
    ///
    /// @return `false` if there is none yet
    boolean next();

    /// The current record's position: larger for every later record, and stable for as long as
    /// the events are kept.
    ///
    /// @return the position
    long position();

    /// What the current record is.
    ///
    /// @return [#FILL], [#BUST], [#CORRECTION] or [#CUT]
    int kind();

    /// The order the current record is for.
    ///
    /// @return the order id
    long orderId();

    /// The trade the current record is one side of.
    ///
    /// @return the fill id
    long fillId();

    /// The order's account.
    ///
    /// @return the account id
    int accountId();

    /// The order's instrument.
    ///
    /// @return the instrument id
    int instrumentId();

    /// The order's side.
    ///
    /// @return 0 for buy, 1 for sell
    int side();

    /// The price of the fill, or the corrected price.
    ///
    /// @return the price
    long price();

    /// The quantity of the fill, or the corrected quantity.
    ///
    /// @return the quantity
    long quantity();

    @Override
    void close();

    /// T-0523 (ADR 061, section 6): whether the current record, a [#CUT], ends `date`: an RFQ marker
    /// every date up to its own; a shard's close each date after the one before it, up to its own; a
    /// shard's first close its own date alone.
    ///
    /// @param date the date, `yyyymmdd`
    /// @return `true` if it ends the date
    default boolean covers(final long date) {
        return kind() == CUT && covers(quantity(), price(), date);
    }

    /// T-0523: whether a cut from `from` (exclusive; [#ANY_EARLIER], or 0 for a first close) to `to` ends
    /// `date`.
    ///
    /// @param from the date before the first it ends
    /// @param to the last date it ends
    /// @param date the date
    /// @return `true` if it ends the date
    static boolean covers(final long from, final long to, final long date) {
        if (from == ANY_EARLIER || from == 0L) {
            return from == 0L ? date == to : date <= to;
        }
        return from < date && date <= to;
    }

    /// What settlement makes of a matching event.
    ///
    /// @param event the event
    /// @return [#FILL], [#BUST], [#CORRECTION], [#CUT] or [#NONE]
    static int kindOf(final MatchingEvent event) {
        if (event.eventType() == EventType.DAY_CLOSED.wireValue()) {
            // T-0523: only a close ends dates; a start or an already is no record of settlement's
            return DayClose.endsDay(event.execType()) ? CUT : NONE;
        }
        if (!EventType.isExecutionReport(event.eventType()) || event.isRequestRefusal()) {
            return NONE;
        }
        int execType = event.execType();
        if (execType == ExecType.PARTIAL_FILL.wireValue() || execType == ExecType.FILL.wireValue()) {
            return FILL;
        }
        if (execType == ExecType.BUST_CANCEL.wireValue()) {
            return BUST;
        }
        if (execType == ExecType.BUST_CORRECT.wireValue()) {
            return CORRECTION;
        }
        return NONE;
    }
}
