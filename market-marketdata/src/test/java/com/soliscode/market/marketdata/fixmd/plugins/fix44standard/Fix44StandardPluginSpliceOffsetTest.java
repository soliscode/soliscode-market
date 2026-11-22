/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd.plugins.fix44standard;

import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;
import com.soliscode.market.api.FillEvent;
import com.soliscode.market.api.Session;
import com.soliscode.market.api.SessionType;
import com.soliscode.market.api.fixmd.spi.events.IncrementalRefreshEvent;
import com.soliscode.market.api.fixmd.spi.events.SecurityStatusEvent;
import com.soliscode.market.api.fixmd.spi.events.SnapshotEvent;
import com.soliscode.market.api.fixmd.spi.events.TradePrintEvent;
import com.soliscode.market.api.fixmd.spi.events.TradingSessionStatusEvent;

import static org.assertj.core.api.Assertions.assertThat;

/// Verifies the `lastMdReqIdSpliceOffset()` accessor contract on
/// `Fix44StandardPlugin` per `substrate-refactor-design.md §2` (T-0109
/// sub-scope C). Each `encodeBody*` call must record a body-relative offset
/// pointing to the byte after the `35=<MsgType><SOH>` prefix for message
/// types that carry `MDReqID` (`35=X`/`35=W`) and `-1` for `35=h`/`35=f`.
/// The accessor's value must reset to `-1` at the start of every encode
/// call so stale values cannot leak across calls.
final class Fix44StandardPluginSpliceOffsetTest {

    /// `35=X<SOH>` and `35=W<SOH>` and `35=h<SOH>` and `35=f<SOH>` are each 5 bytes.
    private static final int MSG_TYPE_PREFIX_LENGTH = 5;

    private static final Session SUBSCRIBER =
            new Session("CLIENT-A", "MARKET", 1, SessionType.MARKET_DATA, Set.of(),
                    false, false, 0L, 0L);

    private Fix44StandardPlugin plugin;
    private byte[] buf;

    @BeforeEach
    void setUp() {
        plugin = new Fix44StandardPlugin();
        buf = new byte[2048];
    }

    @Test
    void defaultAccessorReturnsMinusOneBeforeAnyEncode() {
        assertThat(plugin.lastMdReqIdSpliceOffset()).isEqualTo(-1);
    }

    @Test
    void incrementalRefreshOffsetPointsAfterMsgType() {
        plugin.encodeIncrementalRefreshBody(deltaEvent(42, 100L), buf, 0);

        assertThat(plugin.lastMdReqIdSpliceOffset()).isEqualTo(MSG_TYPE_PREFIX_LENGTH);
    }

    @Test
    void incrementalRefreshOffsetIsRelativeToBodyOffset() {
        final int bodyOffset = 64;
        plugin.encodeIncrementalRefreshBody(deltaEvent(42, 100L), buf, bodyOffset);

        assertThat(plugin.lastMdReqIdSpliceOffset()).isEqualTo(MSG_TYPE_PREFIX_LENGTH);
    }

    @Test
    void snapshotFullRefreshOffsetPointsAfterMsgType() {
        plugin.encodeSnapshotFullRefreshBody(snapshotEvent(7, 200L), buf, 0);

        assertThat(plugin.lastMdReqIdSpliceOffset()).isEqualTo(MSG_TYPE_PREFIX_LENGTH);
    }

    @Test
    void tradePrintOffsetPointsAfterMsgType() {
        plugin.encodeTradePrintBody(tradeEvent(7, 300L), buf, 0);

        assertThat(plugin.lastMdReqIdSpliceOffset()).isEqualTo(MSG_TYPE_PREFIX_LENGTH);
    }

    @Test
    void securityStatusReturnsMinusOne() {
        plugin.encodeSecurityStatusBody(securityStatusEvent(7, 400L, 17), buf, 0);

        assertThat(plugin.lastMdReqIdSpliceOffset()).isEqualTo(-1);
    }

    @Test
    void tradingSessionStatusReturnsMinusOne() {
        plugin.encodeTradingSessionStatusBody(systemEventEvent('2'), buf, 0);

        assertThat(plugin.lastMdReqIdSpliceOffset()).isEqualTo(-1);
    }

    @Test
    void offsetResetsBetweenCalls() {
        plugin.encodeIncrementalRefreshBody(deltaEvent(42, 100L), buf, 0);
        assertThat(plugin.lastMdReqIdSpliceOffset()).isEqualTo(MSG_TYPE_PREFIX_LENGTH);

        plugin.encodeTradingSessionStatusBody(systemEventEvent('2'), buf, 0);

        assertThat(plugin.lastMdReqIdSpliceOffset())
                .as("splice offset must reset to -1 for the next encode (not leak from the prior call)")
                .isEqualTo(-1);
    }

    @Test
    void offsetIsIdempotentWithinFanOutCycle() {
        plugin.encodeIncrementalRefreshBody(deltaEvent(42, 100L), buf, 0);

        final int first = plugin.lastMdReqIdSpliceOffset();
        final int second = plugin.lastMdReqIdSpliceOffset();
        final int third = plugin.lastMdReqIdSpliceOffset();

        assertThat(first).isEqualTo(MSG_TYPE_PREFIX_LENGTH);
        assertThat(second).isEqualTo(first);
        assertThat(third).isEqualTo(first);
    }

    @Test
    void otherSpiCallsDoNotMutateOffset() {
        plugin.encodeIncrementalRefreshBody(deltaEvent(42, 100L), buf, 0);
        final int before = plugin.lastMdReqIdSpliceOffset();

        plugin.parseDialectMdReqExtensions(SUBSCRIBER, null);

        assertThat(plugin.lastMdReqIdSpliceOffset()).isEqualTo(before);
    }

    @Test
    void byteAtSpliceOffsetIsFirstByteOfNextField() {
        plugin.encodeIncrementalRefreshBody(deltaEvent(42, 100L), buf, 0);
        final int splice = plugin.lastMdReqIdSpliceOffset();

        // Plugin emits 35=X<SOH>83=<rptSeq><SOH>... when rptSeq > 0,
        // so the byte at the splice position is the first '8' of '83='.
        assertThat((char) buf[splice]).isEqualTo('8');
    }

    @Test
    void byteAtSpliceOffsetIsFirstByteOfEntryCountWhenRptSeqOmitted() {
        plugin.encodeIncrementalRefreshBody(deltaEvent(42, 0L), buf, 0);
        final int splice = plugin.lastMdReqIdSpliceOffset();

        // With rptSeq=0 the plugin skips 83=...; the first field after MsgType is then
        // 268=NoMDEntries (T-0215: Symbol is inside the entries of a 35=X, not before them).
        assertThat((char) buf[splice]).isEqualTo('2');
    }

    // ------------------------------------------------------------------
    // Event fixtures (mirror Fix44StandardPluginTest's helpers)
    // ------------------------------------------------------------------

    private static IncrementalRefreshEvent deltaEvent(final int instrumentId, final long rptSeq) {
        final int[][] entries = { { 0, 0, 100_5000, 50 }, { 1, 1, 101_0000, 25 } };
        return new IncrementalRefreshEvent() {
            @Override public int instrumentId() { return instrumentId; }
            @Override public CharSequence symbol() { return "INST-" + instrumentId; }
            @Override public long rptSeq() { return rptSeq; }
            @Override public BookDelta delta() {
                return new BookDelta() {
                    @Override public long sequenceNumber() { return rptSeq; }
                    @Override public int instrumentId() { return instrumentId; }
                    @Override public int entryCount() { return entries.length; }
                    @Override public int side(final int i) { return entries[i][0]; }
                    @Override public int updateAction(final int i) { return entries[i][1]; }
                    @Override public long price(final int i) { return entries[i][2]; }
                    @Override public long quantity(final int i) { return entries[i][3]; }
                    @Override public int orderCount(final int i) { return 0; }
                };
            }
            @Override public long sendingTimeNanos() { return 0L; }
            @Override public Object pluginLocalState() { return null; }
        };
    }

    private static SnapshotEvent snapshotEvent(final int instrumentId, final long rptSeq) {
        final long[][] bids = { { 99_5000, 10 } };
        final long[][] asks = { { 100_5000, 8 } };
        return new SnapshotEvent() {
            @Override public int instrumentId() { return instrumentId; }
            @Override public CharSequence symbol() { return "INST-" + instrumentId; }
            @Override public long rptSeq() { return rptSeq; }
            @Override public BookChanged depth() {
                return new BookChanged() {
                    @Override public int instrumentId() { return instrumentId; }
                    @Override public int bidLevelCount() { return bids.length; }
                    @Override public int askLevelCount() { return asks.length; }
                    @Override public long bidPrice(final int level) { return bids[level][0]; }
                    @Override public long bidQuantity(final int level) { return bids[level][1]; }
                    @Override public long askPrice(final int level) { return asks[level][0]; }
                    @Override public long askQuantity(final int level) { return asks[level][1]; }
                };
            }
            @Override public long sendingTimeNanos() { return 0L; }
            @Override public java.util.OptionalInt haltStatus() { return java.util.OptionalInt.empty(); }
            @Override public Object pluginLocalState() { return null; }
        };
    }

    private static TradePrintEvent tradeEvent(final int instrumentId, final long rptSeq) {
        final FillEvent fill = new FillEvent(1L, 99L, 11, instrumentId, 0, 100_5000L, 10L, 20260520L);
        return new TradePrintEvent() {
            @Override public int instrumentId() { return instrumentId; }
            @Override public CharSequence symbol() { return "INST-" + instrumentId; }
            @Override public long rptSeq() { return rptSeq; }
            @Override public FillEvent fill() { return fill; }
            @Override public long sendingTimeNanos() { return 0L; }
            @Override public Object pluginLocalState() { return null; }
        };
    }

    private static SecurityStatusEvent securityStatusEvent(
            final int instrumentId, final long rptSeq, final int status) {
        return new SecurityStatusEvent() {
            @Override public int instrumentId() { return instrumentId; }
            @Override public CharSequence symbol() { return "INST-" + instrumentId; }
            @Override public long rptSeq() { return rptSeq; }
            @Override public int tradingStatus() { return status; }
            @Override public com.soliscode.market.api.fixmd.spi.events.HaltContext halt() { return null; }
            @Override public long sendingTimeNanos() { return 0L; }
            @Override public Object pluginLocalState() { return null; }
        };
    }

    private static TradingSessionStatusEvent systemEventEvent(final char tradSesStatus) {
        return new TradingSessionStatusEvent() {
            @Override public long sendingTimeNanos() { return 0L; }
            @Override public char tradSesStatus() { return tradSesStatus; }
            @Override public long pluginLocalState() { return 0L; }
        };
    }
}
