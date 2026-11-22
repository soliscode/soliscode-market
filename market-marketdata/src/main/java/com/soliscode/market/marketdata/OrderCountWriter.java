/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

import java.nio.charset.StandardCharsets;

/// FieldWriter implementation. Appends NumberOfOrders (346) to each depth entry.
///
/// Active when ORDER_COUNT is in market.market-data.fields.
public class OrderCountWriter implements FieldWriter {

    private static final byte SOH = 1;

    /// Creates a new order-count writer.
    public OrderCountWriter() {}

    @Override
    public int write(final byte[] buffer, final int offset, final DepthCacheEntry entry) {
        if (!entry.hasOrderCounts()) {
            return offset;
        }

        int pos = offset;
        for (int i = 0; i < entry.bidCount(); i++) {
            pos = writeTagValue(buffer, pos, 346, entry.bidOrderCount(i));
        }
        for (int i = 0; i < entry.askCount(); i++) {
            pos = writeTagValue(buffer, pos, 346, entry.askOrderCount(i));
        }
        return pos;
    }

    private int writeTagValue(final byte[] buf, final int off, final int tag, final int value) {
        byte[] tagBytes = Integer.toString(tag).getBytes(StandardCharsets.US_ASCII);
        int pos = off;
        System.arraycopy(tagBytes, 0, buf, pos, tagBytes.length);
        pos += tagBytes.length;
        buf[pos++] = '=';
        byte[] valBytes = Integer.toString(value).getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(valBytes, 0, buf, pos, valBytes.length);
        pos += valBytes.length;
        buf[pos++] = SOH;
        return pos;
    }
}
