/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

import java.nio.charset.StandardCharsets;
import java.util.EnumSet;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BookChanged;

import static org.assertj.core.api.Assertions.assertThat;

/// Byte-encoder unit tests for {@link DepthWriter}, {@link TradingStatusWriter},
/// and {@link LastTradeWriter} — the pure {@link FieldWriter} implementations.
/// Mirrors the OrderCountWriterTest / SessionStatsWriterTest style: drive a
/// {@link DepthCacheEntry}, assert SOH-framed tag/value pairs and the returned
/// write offset.
@Tag("unit")
final class DepthWriterTest {

    private static final char SOH = '\u0001';

    private final byte[] buffer = new byte[1024];

    private static String toAscii(final byte[] buf, final int len) {
        return new String(buf, 0, len, StandardCharsets.US_ASCII);
    }

    private static DepthCacheEntry depthEntry(final String symbol) {
        return new DepthCacheEntry(5, symbol, EnumSet.of(FieldGroup.DEPTH));
    }

    // ---- DepthWriter ----------------------------------------------------

    @Test
    @DisplayName("depth empty book emits symbol and zero entries")
    void depthEmptyBookEmitsSymbolAndZeroEntries() {
        final DepthWriter writer = new DepthWriter();
        final DepthCacheEntry e = depthEntry("AAPL");
        final int end = writer.write(buffer, 0, e);
        final String s = toAscii(buffer, end);

        assertThat(s).isEqualTo("55=AAPL" + SOH + "268=0" + SOH);
        // returned offset == bytes written
        assertThat(end).isEqualTo(("55=AAPL" + SOH + "268=0" + SOH).length());
    }

    @Test
    @DisplayName("depth writes bids then asks with prices and qtys")
    void depthWritesBidsThenAsksWithPricesAndQtys() {
        final DepthWriter writer = new DepthWriter();
        final DepthCacheEntry e = depthEntry("MSFT");
        e.updateFromBookChanged(new StubBookChanged(2, 1));

        final int end = writer.write(buffer, 0, e);
        final String s = toAscii(buffer, end);

        // 268 = bidCount + askCount = 3
        assertThat(s).contains("268=3" + SOH);
        // bids carry MDEntryType 269=0
        assertThat(s).contains("269=0" + SOH);
        // asks carry MDEntryType 269=1
        assertThat(s).contains("269=1" + SOH);
        // prices in 270, qtys in 271
        assertThat(s).contains("270=1000000" + SOH);
        assertThat(s).contains("271=10" + SOH);
        assertThat(s).contains("270=1010000" + SOH); // ask price

        // bid entries appear before ask entries: the first 269=1 comes after
        // the last 269=0.
        assertThat(s.indexOf("269=1")).isGreaterThan(s.indexOf("269=0"));
        // total entry count: 1 symbol + 1 noMDEntries + 3*(type+px+qty)
        final long sohCount = s.chars().filter(c -> c == SOH).count();
        assertThat(sohCount).isEqualTo(2 + 3 * 3);

        // returned offset == byte length written
        assertThat(end).isEqualTo(s.length());
    }

    @Test
    @DisplayName("depth honours starting offset")
    void depthHonoursStartingOffset() {
        final DepthWriter writer = new DepthWriter();
        final DepthCacheEntry e = depthEntry("IBM");
        final int end = writer.write(buffer, 7, e);
        assertThat(end).isGreaterThan(7);
        // bytes before the offset are untouched (still zero)
        for (int i = 0; i < 7; i++) {
            assertThat(buffer[i]).isZero();
        }
    }

    // ---- TradingStatusWriter --------------------------------------------

    @Test
    @DisplayName("trading status emits tag 326 with soh")
    void tradingStatusEmitsTag326WithSoh() {
        final TradingStatusWriter writer = new TradingStatusWriter();
        final DepthCacheEntry e = depthEntry("AAPL");
        e.setTradingStatus(2);

        final int end = writer.write(buffer, 0, e);
        final String s = toAscii(buffer, end);
        assertThat(s).isEqualTo("326=2" + SOH);
        assertThat(end).isEqualTo(s.length());
    }

    // ---- LastTradeWriter ------------------------------------------------

    @Test
    @DisplayName("last trade returns unchanged offset when no trade")
    void lastTradeReturnsUnchangedOffsetWhenNoTrade() {
        final LastTradeWriter writer = new LastTradeWriter();
        final DepthCacheEntry e = depthEntry("AAPL");
        // lastPx() defaults to 0 → early return, offset unchanged
        final int end = writer.write(buffer, 13, e);
        assertThat(end).isEqualTo(13);
    }

    @Test
    @DisplayName("last trade emits trade entry when price present")
    void lastTradeEmitsTradeEntryWhenPricePresent() {
        final LastTradeWriter writer = new LastTradeWriter();
        final DepthCacheEntry e = depthEntry("AAPL");
        e.updateFromFill(1234500L, 25L);

        final int end = writer.write(buffer, 0, e);
        final String s = toAscii(buffer, end);
        // MDEntryType=2 (Trade), price in 270, qty in 271
        assertThat(s).isEqualTo("269=2" + SOH + "270=1234500" + SOH + "271=25" + SOH);
        assertThat(end).isEqualTo(s.length());
    }

    private static final class StubBookChanged implements BookChanged {
        private final int bids;
        private final int asks;

        StubBookChanged(final int bidsArg, final int asksArg) {
            this.bids = bidsArg;
            this.asks = asksArg;
        }

        @Override public int instrumentId()            { return 1; }
        @Override public int bidLevelCount()           { return bids; }
        @Override public int askLevelCount()           { return asks; }
        @Override public long bidPrice(final int l)    { return 1_000_000L; }
        @Override public long bidQuantity(final int l) { return 10L; }
        @Override public long askPrice(final int l)    { return 1_010_000L; }
        @Override public long askQuantity(final int l) { return 10L; }
    }
}
