package com.soliscode.market.audit;

import com.soliscode.market.api.PriceScale;

/// Formats TradeRecord instances into the configured output representation.
///
/// Two formats are supported:
///
///   - `CSV`: comma-separated values, one line per record
///   - `JSON`: JSON Lines (one JSON object per line)
///
///
/// Pre-allocates a StringBuilder to avoid per-record heap allocation.
/// The StringBuilder is cleared and reused for each format call.
public class TradeRecordFormatter {

    /// Output format for trade records.
    public enum Format {
        /// Comma-separated values, one line per record.
        CSV,
        /// JSON Lines, one JSON object per line.
        JSON
    }

    private final Format format;
    private final StringBuilder buffer;

    /// Creates a formatter for the given output format.
    ///
    /// @param formatArg output format (CSV or JSON)
    public TradeRecordFormatter(final Format formatArg) {
        this.format = formatArg;
        this.buffer = new StringBuilder(256);
    }

    /// Formats the record and returns a reference to the internal buffer.
    ///
    /// The returned `CharSequence` is valid only until the next call to
    /// `format()`. Callers must consume or copy the content before
    /// calling again.
    ///
    /// @param record trade record to format
    /// @return formatted representation (reference to internal buffer)
    public CharSequence format(final TradeRecord record) {
        buffer.setLength(0);
        switch (format) {
            case CSV  -> formatCsv(record);
            case JSON -> formatJson(record);
        }
        return buffer;
    }

    private void formatCsv(final TradeRecord record) {
        buffer.append(record.orderId()).append(',')
              .append(record.instrumentId()).append(',')
              .append(record.side()).append(',');
        // T-0290 (ADR 046): the price as a decimal, without the scale implied.
        PriceScale.appendTo(buffer, record.fillPrice()).append(',')
              .append(record.fillQuantity()).append(',')
              .append(record.cumulativeQuantity()).append(',')
              .append(record.leavesQuantity()).append(',')
              .append(record.timestampNanos());
    }

    private void formatJson(final TradeRecord record) {
        buffer.append("{\"orderId\":").append(record.orderId())
              .append(",\"instrumentId\":").append(record.instrumentId())
              .append(",\"side\":").append(record.side())
              .append(",\"fillPrice\":\"");
        PriceScale.appendTo(buffer, record.fillPrice()).append('"')
              .append(",\"fillQuantity\":").append(record.fillQuantity())
              .append(",\"cumulativeQuantity\":").append(record.cumulativeQuantity())
              .append(",\"leavesQuantity\":").append(record.leavesQuantity())
              .append(",\"timestampNanos\":").append(record.timestampNanos())
              .append('}');
    }
}
