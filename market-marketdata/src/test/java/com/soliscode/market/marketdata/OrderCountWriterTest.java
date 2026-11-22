/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

import java.util.EnumSet;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class OrderCountWriterTest {

    private final OrderCountWriter writer = new OrderCountWriter();
    private final byte[] buffer = new byte[512];

    @Test
    @DisplayName("write returns unchanged offset when order counts disabled")
    void writeReturnsUnchangedOffsetWhenOrderCountsDisabled() {
        // No ORDER_COUNT field group → hasOrderCounts() = false
        DepthCacheEntry e = new DepthCacheEntry(5, "AAPL", EnumSet.of(FieldGroup.DEPTH));
        int end = writer.write(buffer, 0, e);
        assertThat(end).isEqualTo(0);
    }

    @Test
    @DisplayName("write emits tag 346 for each bid level")
    void writeEmitsTag346ForEachBidLevel() {
        DepthCacheEntry e = new DepthCacheEntry(5, "AAPL",
                EnumSet.of(FieldGroup.DEPTH, FieldGroup.ORDER_COUNT));
        // updateFromBookChanged sets bidCount=1, askCount=0; bidOrderCount defaults to 0
        e.updateFromBookChanged(new StubBookChanged(1, 0));

        int end = writer.write(buffer, 0, e);
        String result = toAscii(buffer, end);

        // tag 346=0 (default order count) is still emitted for each bid level
        assertThat(result).contains("346=");
        assertThat(end).isGreaterThan(0);
    }

    @Test
    @DisplayName("write emits tag 346 for each ask level")
    void writeEmitsTag346ForEachAskLevel() {
        DepthCacheEntry e = new DepthCacheEntry(5, "AAPL",
                EnumSet.of(FieldGroup.DEPTH, FieldGroup.ORDER_COUNT));
        e.updateFromBookChanged(new StubBookChanged(0, 1));

        int end = writer.write(buffer, 0, e);
        String result = toAscii(buffer, end);

        assertThat(result).contains("346=");
        assertThat(end).isGreaterThan(0);
    }

    @Test
    @DisplayName("write returns zero when no levels")
    void writeReturnsZeroWhenNoLevels() {
        DepthCacheEntry e = new DepthCacheEntry(5, "AAPL",
                EnumSet.of(FieldGroup.DEPTH, FieldGroup.ORDER_COUNT));
        // Empty book
        e.updateFromBookChanged(new StubBookChanged(0, 0));

        int end = writer.write(buffer, 0, e);
        assertThat(end).isEqualTo(0);
    }

    private static String toAscii(final byte[] buf, final int len) {
        return new String(buf, 0, len, java.nio.charset.StandardCharsets.US_ASCII);
    }

    private static final class StubBookChanged implements com.soliscode.market.api.BookChanged {
        private final int bids, asks;
        StubBookChanged(final int bidsArg, final int asksArg) {
            this.bids = bidsArg; this.asks = asksArg;
        }
        @Override public int instrumentId()      { return 1; }
        @Override public int bidLevelCount()     { return bids; }
        @Override public int askLevelCount()     { return asks; }
        @Override public long bidPrice(final int l)    { return 100_0000L; }
        @Override public long bidQuantity(final int l) { return 10L; }
        @Override public long askPrice(final int l)    { return 101_0000L; }
        @Override public long askQuantity(final int l) { return 10L; }
    }
}
