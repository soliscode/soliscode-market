/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.audit;

import java.util.concurrent.TimeUnit;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.EventType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.RfqEvent;

/// T-0307 (ADR 049): what audit records of an event, if anything.
public final class TradeRecords {

    private TradeRecords() {
    }

    /// Whether a matching event is one audit records: an execution report of a fill, a bust or a
    /// correction (not a request's refusal).
    ///
    /// @param event the event
    /// @return `true` if [#ofMatching] makes a record of it
    public static boolean isRecorded(final MatchingEvent event) {
        if (!EventType.isExecutionReport(event.eventType()) || event.isRequestRefusal()) {
            return false;
        }
        int execType = event.execType();
        return execType == ExecType.PARTIAL_FILL.wireValue() || execType == ExecType.FILL.wireValue()
                || execType == ExecType.BUST_CANCEL.wireValue() || execType == ExecType.BUST_CORRECT.wireValue();
    }

    /// The record of one side of an order-book execution, or `null` for an event audit does not
    /// record.
    ///
    /// @param event the event
    /// @param source where it was read
    /// @param position its position there
    /// @param tradeDates the trading dates
    /// @return the record, or `null`
    public static @Nullable TradeRecord ofMatching(final MatchingEvent event, final int source, final long position,
                                                   final TradeDateFunction tradeDates) {
        if (!isRecorded(event)) {
            return null;
        }
        return ofMatching(event.execType(), event.fillId(), event.orderId(), event.accountId(), event.instrumentId(),
                event.side(), event.fillPrice(), event.fillQuantity(), event.cumulativeQuantity(),
                event.leavesQuantity(), TimeUnit.NANOSECONDS.toMillis(event.executionTimestampNs()), source,
                position, tradeDates);
    }

    /// The record of one side of an order-book execution, from its fields.
    ///
    /// @param execType the ExecType
    /// @param fillId the event's fill id (a bust's or correction's names the original fill)
    /// @param orderId the order
    /// @param accountId the account
    /// @param instrumentId the instrument
    /// @param side the side
    /// @param price the price
    /// @param quantity the quantity
    /// @param cumQty the order's filled quantity
    /// @param leavesQty the order's open quantity
    /// @param timeMs the execution time, epoch milliseconds
    /// @param source where it was read
    /// @param position its position there
    /// @param tradeDates the trading dates
    /// @return the record
    public static TradeRecord ofMatching(final int execType, final long fillId, final long orderId,
                                         final int accountId, final int instrumentId, final int side,
                                         final long price, final long quantity, final long cumQty,
                                         final long leavesQty, final long timeMs, final int source,
                                         final long position, final TradeDateFunction tradeDates) {
        long tradeId = fillId;
        long refTradeId = 0L;
        if (execType == ExecType.BUST_CANCEL.wireValue()) {
            refTradeId = fillId;
        } else if (execType == ExecType.BUST_CORRECT.wireValue()) {
            // As settlement and the event feed name it: the corrected fill's own id.
            refTradeId = fillId;
            tradeId = fillId ^ Long.MIN_VALUE;
        }
        return new TradeRecord(TradeRecord.ORDER_BOOK, execType, tradeId, refTradeId, orderId, accountId,
                instrumentId, side, price, quantity, cumQty, leavesQty, timeMs,
                tradeDates.tradeDate(instrumentId, timeMs), source, position, 0L, 0, 0L, 0L);
    }

    /// T-0524 (ADR 063, section 2): the record of one side of an order-book execution read from a matching
    /// cluster's output, keyed by the output record's identity, or `null` for an event audit does not record.
    ///
    /// @param event the event
    /// @param place where the output record is
    /// @param tradeDates the trading dates
    /// @return the record, or `null`
    public static @Nullable TradeRecord ofOutput(final MatchingEvent event, final OutputPlace place,
                                                 final TradeDateFunction tradeDates) {
        TradeRecord record = ofMatching(event, place.shard(), place.commandNumber(), tradeDates);
        if (record == null) {
            return null;
        }
        return new TradeRecord(record.mechanism(), record.execType(), record.tradeId(), record.refTradeId(),
                record.orderId(), record.accountId(), record.instrumentId(), record.side(), record.price(),
                record.quantity(), record.cumulativeQuantity(), record.leavesQuantity(), record.transactTimeMs(),
                record.tradeDate(), place.shard(), place.commandNumber(), place.incarnation(), place.count(),
                place.recordNumber(), place.logPosition());
    }

    /// The record of one leg of an RFQ trade, or `null` for any other RFQ event.
    ///
    /// @param event the event
    /// @param source where it was read
    /// @param position its position there
    /// @param tradeDates the trading dates
    /// @return the record, or `null`
    public static @Nullable TradeRecord ofRfq(final RfqEvent event, final int source, final long position,
                                              final TradeDateFunction tradeDates) {
        if (event.eventType() != RfqEvent.TRADE_EXECUTED) {
            return null;
        }
        long timeMs = event.transactTimeMs();
        return new TradeRecord(TradeRecord.RFQ, ExecType.FILL.wireValue(), event.tradeId(), 0L, event.rfqId(),
                event.accountId(), event.instrumentId(), event.side(), event.price(), event.quantity(),
                event.quantity(), 0L, timeMs, tradeDates.tradeDate(event.instrumentId(), timeMs), source, position,
                // T-0614 (ADR 066): on RFQ's cluster, the output record the leg was copied from; 0 off it.
                event.logIncarnation(), 0, event.recordNumber(), 0L);
    }

    /// T-0617 (ADR 067, section 4): the record of one leg of an RFQ trade read from RFQ's output, keyed by the
    /// output record's identity as a matching cluster's record is ([#ofOutput]): RFQ's shard, the log incarnation,
    /// the command number and the record's count, with its record number and log position; `null` for any other
    /// RFQ event.
    ///
    /// @param event the event
    /// @param place where the output record is
    /// @param tradeDates the trading dates
    /// @return the record, or `null`
    public static @Nullable TradeRecord ofRfqOutput(final RfqEvent event, final OutputPlace place,
                                                    final TradeDateFunction tradeDates) {
        TradeRecord record = ofRfq(event, place.shard(), place.commandNumber(), tradeDates);
        if (record == null) {
            return null;
        }
        return new TradeRecord(record.mechanism(), record.execType(), record.tradeId(), record.refTradeId(),
                record.orderId(), record.accountId(), record.instrumentId(), record.side(), record.price(),
                record.quantity(), record.cumulativeQuantity(), record.leavesQuantity(), record.transactTimeMs(),
                record.tradeDate(), place.shard(), place.commandNumber(), place.incarnation(), place.count(),
                place.recordNumber(), place.logPosition());
    }
}
