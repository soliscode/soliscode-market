/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

import java.nio.charset.StandardCharsets;

/// FieldWriter implementation. Writes SecurityTradingStatus (326) as a top-level field.
///
/// Active when TRADING_STATUS is in market.market-data.fields.
public class TradingStatusWriter implements FieldWriter {

    private static final byte SOH = 1;

    /// Creates a new trading-status writer.
    public TradingStatusWriter() {}

    @Override
    public int write(final byte[] buffer, final int offset, final DepthCacheEntry entry) {
        byte[] tagBytes = "326=".getBytes(StandardCharsets.US_ASCII);
        int pos = offset;
        System.arraycopy(tagBytes, 0, buffer, pos, tagBytes.length);
        pos += tagBytes.length;
        byte[] valBytes = Integer.toString(entry.tradingStatus()).getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(valBytes, 0, buffer, pos, valBytes.length);
        pos += valBytes.length;
        buffer[pos++] = SOH;
        return pos;
    }
}
