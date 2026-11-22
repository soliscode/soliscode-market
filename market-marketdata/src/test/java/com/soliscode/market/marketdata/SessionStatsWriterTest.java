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
class SessionStatsWriterTest {

    private static final char SOH = 1;

    private final SessionStatsWriter writer = new SessionStatsWriter();
    private final byte[] buffer = new byte[512];

    private DepthCacheEntry entryWithStats() {
        DepthCacheEntry e = new DepthCacheEntry(5, "AAPL",
                EnumSet.of(FieldGroup.DEPTH));
        // Seed stats via updateFromFill
        e.updateFromFill(200_0000L, 10L); // highPx=lowPx=openPx=200.0, totalVolume=10
        e.updateFromFill(100_0000L, 5L);  // lowPx→100.0, totalVolume=15
        e.setClosePx(150_0000L);
        return e;
    }

    @Test
    @DisplayName("write returns unchanged offset when all stats are zero")
    void writeReturnsUnchangedOffsetWhenAllStatsAreZero() {
        DepthCacheEntry e = new DepthCacheEntry(5, "AAPL", EnumSet.of(FieldGroup.DEPTH));
        int endOffset = writer.write(buffer, 0, e);
        assertThat(endOffset).isEqualTo(0);
    }

    @Test
    @DisplayName("write emits high px entry when high px non zero")
    void writeEmitsHighPxEntryWhenHighPxNonZero() {
        DepthCacheEntry e = entryWithStats();
        int end = writer.write(buffer, 0, e);
        String result = toAscii(buffer, end);
        // MDEntryType=7 (High)
        assertThat(result).contains("269=7" + SOH);
    }

    @Test
    @DisplayName("write emits low px entry when low px non zero")
    void writeEmitsLowPxEntryWhenLowPxNonZero() {
        DepthCacheEntry e = entryWithStats();
        int end = writer.write(buffer, 0, e);
        String result = toAscii(buffer, end);
        // MDEntryType=8 (Low)
        assertThat(result).contains("269=8" + SOH);
    }

    @Test
    @DisplayName("write emits open px entry when open px non zero")
    void writeEmitsOpenPxEntryWhenOpenPxNonZero() {
        DepthCacheEntry e = entryWithStats();
        int end = writer.write(buffer, 0, e);
        String result = toAscii(buffer, end);
        // MDEntryType=4 (Open)
        assertThat(result).contains("269=4" + SOH);
    }

    @Test
    @DisplayName("write emits close px entry when close px non zero")
    void writeEmitsClosePxEntryWhenClosePxNonZero() {
        DepthCacheEntry e = entryWithStats();
        int end = writer.write(buffer, 0, e);
        String result = toAscii(buffer, end);
        // MDEntryType=5 (Close)
        assertThat(result).contains("269=5" + SOH);
    }

    @Test
    @DisplayName("write emits total volume entry when total volume non zero")
    void writeEmitsTotalVolumeEntryWhenTotalVolumeNonZero() {
        DepthCacheEntry e = entryWithStats();
        int end = writer.write(buffer, 0, e);
        String result = toAscii(buffer, end);
        // MDEntryType=B (TradeVolume), Qty tag 271
        assertThat(result).contains("269=B" + SOH);
        assertThat(result).contains("271=15" + SOH);
    }

    @Test
    @DisplayName("write respects start offset")
    void writeRespectsStartOffset() {
        DepthCacheEntry e = entryWithStats();
        int startOffset = 50;
        int end = writer.write(buffer, startOffset, e);
        assertThat(end).isGreaterThan(startOffset);
    }

    private static String toAscii(final byte[] buf, final int len) {
        return new String(buf, 0, len, java.nio.charset.StandardCharsets.US_ASCII);
    }
}
