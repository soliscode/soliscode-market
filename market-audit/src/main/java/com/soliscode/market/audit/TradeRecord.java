/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.audit;

/// One side of a trade, as audit records it (T-0307, ADR 049): an order-book fill, bust or
/// correction, or one leg of an RFQ trade.
///
/// @param mechanism          [#ORDER_BOOK] or [#RFQ]
/// @param execType           the execution's ExecType: 1 partial fill, 2 fill, 7 bust, 8 correction
/// @param tradeId            the id both sides share: the order-book fill id (a correction's own,
///                           `fillId ^ Long.MIN_VALUE`), or the RFQ trade id; 0 for an auction fill
/// @param refTradeId         a bust's or a correction's original fill id; 0 otherwise
/// @param orderId            the order (for an RFQ leg, the RFQ id)
/// @param accountId          the side's account, 0 for none
/// @param instrumentId       the instrument
/// @param side               0 buy, 1 sell
/// @param price              the price (`PriceScale`)
/// @param quantity           the quantity
/// @param cumulativeQuantity the order's filled quantity after it
/// @param leavesQuantity     the order's open quantity after it
/// @param transactTimeMs     when it executed, epoch milliseconds (venue clock)
/// @param tradeDate          its trading date, `yyyymmdd`
/// @param source             where it was read: 0 matching's journal, 15 RFQ's (T-0617: RFQ's output); T-0524: a
///                           shard's number for a record of a matching cluster's output
///                           (`logIncarnation` not 0)
/// @param position           its position in that source; 0 when fed by the pollers; T-0524: the
///                           command number of a shard's output record
/// @param logIncarnation     T-0524 (ADR 063): the incarnation of a shard's output record; 0 for a
///                           record of a queue or the pollers
/// @param count              T-0524: the output record's count within its command, from 1; 0 otherwise
/// @param recordNumber       T-0524: the output record's number in the shard's output; 0 otherwise
/// @param logPosition        T-0524: where the output record's entry ends in the shard's log; 0 otherwise
public record TradeRecord(
        int mechanism,
        int execType,
        long tradeId,
        long refTradeId,
        long orderId,
        int accountId,
        int instrumentId,
        int side,
        long price,
        long quantity,
        long cumulativeQuantity,
        long leavesQuantity,
        long transactTimeMs,
        int tradeDate,
        int source,
        long position,
        long logIncarnation,
        int count,
        long recordNumber,
        long logPosition) implements AuditRecord {

    /// An order-book trade.
    public static final int ORDER_BOOK = 0;
    /// An RFQ trade.
    public static final int RFQ = 1;
    /// The source of matching's events.
    public static final int SOURCE_MATCHING = 0;
    /// The source of the RFQ engine's events (the shard the RFQ trade id reserves, ADR 048).
    public static final int SOURCE_RFQ = 15;

    /// T-0524: whether the record is of a matching cluster's output, keyed by its identity.
    ///
    /// @return `true` for an output record
    public boolean ofOutput() {
        return logIncarnation != 0L;
    }

    /// The mechanism's name, as written.
    ///
    /// @return `ORDER_BOOK` or `RFQ`
    public String mechanismName() {
        return mechanism == RFQ ? "RFQ" : "ORDER_BOOK";
    }
}
