/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

import java.nio.charset.StandardCharsets;

/// FieldWriter implementation for the core depth (bid/ask levels).
///
/// Writes Symbol (55), NoMDEntries (268), and bid/ask entries with
/// MDEntryType (269), MDEntryPx (270), MDEntrySize (271).
///
/// Always present in the composed writer chain.
public class DepthWriter implements FieldWriter {

    private static final byte SOH = 1;

    /// Creates a new depth writer.
    public DepthWriter() {}

    @Override
    public int write(final byte[] buffer, final int offset, final DepthCacheEntry entry) {
        int pos = offset;
        // Tag 55=Symbol
        pos = writeTagValue(buffer, pos, 55, entry.symbol());

        int totalEntries = entry.bidCount() + entry.askCount();
        // Tag 268=NoMDEntries
        pos = writeTagValue(buffer, pos, 268, totalEntries);

        // Bid entries (MDEntryType=0 = Bid)
        for (int i = 0; i < entry.bidCount(); i++) {
            pos = writeTagValue(buffer, pos, 269, "0");
            pos = writeTagValue(buffer, pos, 270, entry.bidPrice(i));
            pos = writeTagValue(buffer, pos, 271, entry.bidQty(i));
        }

        // Ask entries (MDEntryType=1 = Offer)
        for (int i = 0; i < entry.askCount(); i++) {
            pos = writeTagValue(buffer, pos, 269, "1");
            pos = writeTagValue(buffer, pos, 270, entry.askPrice(i));
            pos = writeTagValue(buffer, pos, 271, entry.askQty(i));
        }

        return pos;
    }

    private int writeTagValue(final byte[] buf, final int off, final int tag, final String value) {
        int pos = writeInt(buf, off, tag);
        buf[pos++] = '=';
        byte[] valueBytes = value.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(valueBytes, 0, buf, pos, valueBytes.length);
        pos += valueBytes.length;
        buf[pos++] = SOH;
        return pos;
    }

    private int writeTagValue(final byte[] buf, final int off, final int tag, final int value) {
        return writeTagValue(buf, off, tag, Integer.toString(value));
    }

    private int writeTagValue(final byte[] buf, final int off, final int tag, final long value) {
        return writeTagValue(buf, off, tag, Long.toString(value));
    }

    private int writeInt(final byte[] buf, final int off, final int value) {
        byte[] bytes = Integer.toString(value).getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(bytes, 0, buf, off, bytes.length);
        return off + bytes.length;
    }
}
