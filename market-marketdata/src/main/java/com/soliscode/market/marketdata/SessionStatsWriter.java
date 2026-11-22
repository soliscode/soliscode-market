/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

import java.nio.charset.StandardCharsets;

/// FieldWriter implementation. Appends MDEntryType=7 (High), 8 (Low), 4 (Opening), 5 (Closing),
/// B (TradeVolume) entries.
///
/// Active when SESSION_STATS is in market.market-data.fields.
/// Entries with zero price are omitted.
public class SessionStatsWriter implements FieldWriter {

    private static final byte SOH = 1;

    /// Creates a new session-stats writer.
    public SessionStatsWriter() {}

    @Override
    public int write(final byte[] buffer, final int offset, final DepthCacheEntry entry) {
        int pos = offset;
        // High price (MDEntryType=7)
        if (entry.highPx()
            != 0) {
            pos = writeEntry(buffer, pos, "7", entry.highPx());
        }
        // Low price (MDEntryType=8)
        if (entry.lowPx()
            != 0) {
            pos = writeEntry(buffer, pos, "8", entry.lowPx());
        }
        // Opening price (MDEntryType=4)
        if (entry.openPx()
            != 0) {
            pos = writeEntry(buffer, pos, "4", entry.openPx());
        }
        // Closing price (MDEntryType=5)
        if (entry.closePx()
            != 0) {
            pos = writeEntry(buffer, pos, "5", entry.closePx());
        }
        // Trade volume (MDEntryType=B)
        if (entry.totalVolume()
            != 0) {
            pos = writeTagValue(buffer, pos, 269, "B");
            pos = writeTagValue(buffer, pos, 271, entry.totalVolume());
        }
        return pos;
    }

    private int writeEntry(final byte[] buffer, final int offset, final String mdEntryType, final long price) {
        int pos = writeTagValue(buffer, offset, 269, mdEntryType);
        pos = writeTagValue(buffer, pos, 270, price);
        return pos;
    }

    private int writeTagValue(final byte[] buf, final int off, final int tag, final String value) {
        byte[] tagBytes = Integer.toString(tag).getBytes(StandardCharsets.US_ASCII);
        int pos = off;
        System.arraycopy(tagBytes, 0, buf, pos, tagBytes.length);
        pos += tagBytes.length;
        buf[pos++] = '=';
        byte[] valBytes = value.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(valBytes, 0, buf, pos, valBytes.length);
        pos += valBytes.length;
        buf[pos++] = SOH;
        return pos;
    }

    private int writeTagValue(final byte[] buf, final int off, final int tag, final long value) {
        return writeTagValue(buf, off, tag, Long.toString(value));
    }
}
