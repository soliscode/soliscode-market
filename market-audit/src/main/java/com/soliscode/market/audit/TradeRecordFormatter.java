/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.audit;

import com.soliscode.market.api.PriceScale;

/// Formats a [TradeRecord] as one line: CSV or JSON. T-0307: the mechanism, ExecType, trade ids,
/// account, transact time, trading date, and the source and position it was read from.
///
/// CSV columns: `mechanism,execType,tradeId,refTradeId,orderId,accountId,instrumentId,side,price,
/// quantity,cumulativeQuantity,leavesQuantity,transactTimeMs,tradeDate,source,position,logIncarnation,count,
/// recordNumber,logPosition` (no header). T-0524 (ADR 063): the last four are the identity of a matching
/// cluster's output record (`source` is then its shard and `position` its command number; the incarnation in
/// hex), and 0 for a record read from a queue or fed by the pollers.
///
/// Thread safety: not thread-safe; reuses one buffer.
public class TradeRecordFormatter {

    /// The line format.
    public enum Format {
        /// Comma-separated values, no header.
        CSV,
        /// One JSON object per line.
        JSON
    }

    private final Format format;
    private final StringBuilder buffer;

    /// Creates a formatter.
    ///
    /// @param formatArg the format
    public TradeRecordFormatter(final Format formatArg) {
        this.format = formatArg;
        this.buffer = new StringBuilder(256);
    }

    /// Formats a record; the result is valid until the next call.
    ///
    /// @param record the record
    /// @return the line, without its end
    public CharSequence format(final TradeRecord record) {
        buffer.setLength(0);
        switch (format) {
            case CSV  -> formatCsv(record);
            case JSON -> formatJson(record);
        }
        return buffer;
    }

    private void formatCsv(final TradeRecord record) {
        buffer.append(record.mechanismName()).append(',')
              .append(record.execType()).append(',')
              .append(record.tradeId()).append(',')
              .append(record.refTradeId()).append(',')
              .append(record.orderId()).append(',')
              .append(record.accountId()).append(',')
              .append(record.instrumentId()).append(',')
              .append(record.side()).append(',');
        // T-0290 (ADR 046): the price as a decimal, without the scale implied.
        PriceScale.appendTo(buffer, record.price()).append(',')
              .append(record.quantity()).append(',')
              .append(record.cumulativeQuantity()).append(',')
              .append(record.leavesQuantity()).append(',')
              .append(record.transactTimeMs()).append(',')
              .append(record.tradeDate()).append(',')
              .append(record.source()).append(',')
              .append(record.position()).append(',')
              .append(Long.toHexString(record.logIncarnation())).append(',')
              .append(record.count()).append(',')
              .append(record.recordNumber()).append(',')
              .append(record.logPosition());
    }

    private void formatJson(final TradeRecord record) {
        buffer.append("{\"mechanism\":\"").append(record.mechanismName()).append('"')
              .append(",\"execType\":").append(record.execType())
              .append(",\"tradeId\":").append(record.tradeId())
              .append(",\"refTradeId\":").append(record.refTradeId())
              .append(",\"orderId\":").append(record.orderId())
              .append(",\"accountId\":").append(record.accountId())
              .append(",\"instrumentId\":").append(record.instrumentId())
              .append(",\"side\":").append(record.side())
              .append(",\"price\":\"");
        PriceScale.appendTo(buffer, record.price()).append('"')
              .append(",\"quantity\":").append(record.quantity())
              .append(",\"cumulativeQuantity\":").append(record.cumulativeQuantity())
              .append(",\"leavesQuantity\":").append(record.leavesQuantity())
              .append(",\"transactTimeMs\":").append(record.transactTimeMs())
              .append(",\"tradeDate\":").append(record.tradeDate())
              .append(",\"source\":").append(record.source())
              .append(",\"position\":").append(record.position())
              .append(",\"logIncarnation\":\"").append(Long.toHexString(record.logIncarnation())).append('"')
              .append(",\"count\":").append(record.count())
              .append(",\"recordNumber\":").append(record.recordNumber())
              .append(",\"logPosition\":").append(record.logPosition())
              .append('}');
    }
}
