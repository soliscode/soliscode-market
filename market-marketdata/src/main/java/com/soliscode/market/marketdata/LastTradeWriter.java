/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

import java.nio.charset.StandardCharsets;

/// FieldWriter implementation. Appends an MDEntryType=2 (Trade) entry with last trade price and quantity.
///
/// Active when LAST_TRADE is in market.market-data.fields. Omitted if no trade has occurred.
public class LastTradeWriter implements FieldWriter {

    private static final byte SOH = 1;

    /// Creates a new last-trade writer.
    public LastTradeWriter() {}

    @Override
    public int write(final byte[] buffer, final int offset, final DepthCacheEntry entry) {
        if (entry.lastPx() == 0) {
            return offset; // no trade yet
        }

        int pos = offset;
        // MDEntryType=2 = Trade
        pos = writeTagValue(buffer, pos, 269, "2");
        pos = writeTagValue(buffer, pos, 270, entry.lastPx());
        pos = writeTagValue(buffer, pos, 271, entry.lastQty());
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
