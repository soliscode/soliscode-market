/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eod;

import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.List;

/// Default SettlementFormat implementation. Writes one header row followed by
/// one row per SettlementRecord.
///
/// Columns: businessDate, accountId, instrumentId, symbol, longQty, shortQty,
/// netQty, grossTraded, settledFillCount, settlementDate.
///
/// Thread safety: stateless; safe for concurrent use.
public class CsvSettlementFormat implements SettlementFormat {

    /// The first field of the trailer record, which follows the data rows.
    public static final String TRAILER = "TRAILER";

    private static final String HEADER =
        "businessDate,accountId,instrumentId,symbol," +
        "longQty,shortQty,netQty,grossTraded,settledFillCount,settlementDate\n";

    /// Creates a new CSV settlement format writer.
    public CsvSettlementFormat() {}

    @Override
    public String fileExtension() {
        return "csv";
    }

    @Override
    public void write(final List<SettlementRecord> records, final OutputStream out) throws IOException {
        Writer writer = new OutputStreamWriter(out, StandardCharsets.UTF_8);
        StringBuilder buffer = new StringBuilder(256);

        writer.write(HEADER);

        long controlSum = 0L;
        for (final SettlementRecord record : records) {
            controlSum += Math.abs(record.netQty());
            buffer.setLength(0);
            buffer.append(record.businessDate()).append(',')
                  .append(record.accountId()).append(',')
                  .append(record.instrumentId()).append(',')
                  .append(record.symbol()).append(',')
                  .append(record.longQty()).append(',')
                  .append(record.shortQty()).append(',')
                  .append(record.netQty()).append(',')
                  .append(record.grossTraded()).append(',')
                  .append(record.settledFillCount()).append(',')
                  .append(record.settlementDate()).append('\n');
            writer.write(buffer.toString());
        }
        writer.write(TRAILER + ",RecordCount=" + records.size() + ",ControlSum=" + controlSum + "\n");
        writer.flush();
    }
}
