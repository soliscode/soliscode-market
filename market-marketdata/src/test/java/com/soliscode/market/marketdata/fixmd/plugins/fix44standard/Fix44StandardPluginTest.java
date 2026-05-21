package com.soliscode.market.marketdata.fixmd.plugins.fix44standard;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;
import com.soliscode.market.api.FillEvent;
import com.soliscode.market.api.Session;
import com.soliscode.market.api.SessionType;
import com.soliscode.market.api.fixmd.spi.MdRejectReason;
import com.soliscode.market.api.fixmd.spi.events.IncrementalRefreshEvent;
import com.soliscode.market.api.fixmd.spi.events.SecurityStatusEvent;
import com.soliscode.market.api.fixmd.spi.events.SnapshotEvent;
import com.soliscode.market.api.fixmd.spi.events.TradePrintEvent;
import com.soliscode.market.api.fixmd.spi.events.TradingSessionStatusEvent;

import static org.assertj.core.api.Assertions.assertThat;

final class Fix44StandardPluginTest {

    private static final byte SOH = 0x01;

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
    void manifestReportsFix44() {
        assertThat(plugin.manifest().formatId()).isEqualTo("fix.4.4.standard");
        assertThat(plugin.manifest().beginString()).isEqualTo("FIX.4.4");
        assertThat(plugin.manifest().extendsBase()).isEmpty();
        assertThat(plugin.manifest().applVerId()).isEmpty();
    }

    @Test
    void incrementalRefreshBodyEmitsSymbolAndRawFixedPointPrice() {
        final int len = plugin.encodeIncrementalRefreshBody(
                event(42, 100L, new int[][] {
                        { 0, 0, 100_5000, 50 },
                        { 1, 1, 101_0000, 25 },
                }), buf, 0);

        final Map<String, String> tags = parseTags(buf, 0, len);
        assertThat(tags).containsEntry("35", "X");
        assertThat(tags).containsEntry("55", "INST-42");
        assertThat(tags).containsEntry("83", "100");
        assertThat(tags).containsEntry("268", "2");
        assertThat(tags).containsEntry("270", "1005000");
    }

    @Test
    void snapshotFullRefreshAggregatesBidsAndAsks() {
        final int len = plugin.encodeSnapshotFullRefreshBody(
                snapshotEvent(7, 200L, new long[][] { { 99_5000, 10 }, { 99_0000, 5 } },
                        new long[][] { { 100_5000, 8 } }),
                buf, 0);

        final Map<String, String> tags = parseTags(buf, 0, len);
        assertThat(tags).containsEntry("35", "W");
        assertThat(tags).containsEntry("55", "INST-7");
        assertThat(tags).containsEntry("83", "200");
        assertThat(tags).containsEntry("268", "3");
        assertThat(tags).containsEntry("270", "995000");
    }

    @Test
    void tradePrintBodyEmitsTradeEntry() {
        final FillEvent fill = new FillEvent(
                1L, 99L, 11, 7, 0, 100_5000L, 10L, 20260519L);
        final int len = plugin.encodeTradePrintBody(
                tradeEvent(7, 300L, fill), buf, 0);

        final Map<String, String> tags = parseTags(buf, 0, len);
        assertThat(tags).containsEntry("35", "X");
        assertThat(tags).containsEntry("55", "INST-7");
        assertThat(tags).containsEntry("268", "1");
        assertThat(tags).containsEntry("269", "2");
        assertThat(tags).containsEntry("270", "1005000");
        assertThat(tags).containsEntry("271", "10");
    }

    @Test
    void snapshotFullRefreshIncludesTradingStatusRow_whenHalted() {
        // T-0035: 35=W carries an extra `MDEntryType='f'` row when the
        // instrument is not CONTINUOUS so MD subscribers receive the
        // halt signal without a separate 35=f.
        final int len = plugin.encodeSnapshotFullRefreshBody(
                snapshotEvent(7, 200L,
                        new long[][] { { 99_5000, 10 } },
                        new long[][] { { 100_5000, 8 } },
                        java.util.OptionalInt.of(2)),
                buf, 0);

        final Map<String, String> tags = parseTags(buf, 0, len);
        assertThat(tags).containsEntry("35", "W");
        assertThat(tags).containsEntry("268", "3"); // 1 bid + 1 ask + 1 trading-status row
        assertThat(tags).containsEntry("326", "2");
    }

    @Test
    void securityStatusBodyEmitsTradingStatus() {
        final int len = plugin.encodeSecurityStatusBody(
                securityStatusEvent(7, 400L, 17),
                buf, 0);

        final Map<String, String> tags = parseTags(buf, 0, len);
        assertThat(tags).containsEntry("35", "f");
        assertThat(tags).containsEntry("55", "INST-7");
        assertThat(tags).containsEntry("326", "17");
        assertThat(tags).doesNotContainKey("327");
    }

    @Test
    void securityStatusBodyEmitsHaltReasonWhenNonZero() {
        final int len = plugin.encodeSecurityStatusBody(
                securityStatusEvent(7, 401L, 2, 1),
                buf, 0);

        final Map<String, String> tags = parseTags(buf, 0, len);
        assertThat(tags).containsEntry("35", "f");
        assertThat(tags).containsEntry("326", "2");
        assertThat(tags).containsEntry("327", "1");
    }

    @Test
    void systemEventBodyEmitsTradSesStatus() {
        final int len = plugin.encodeTradingSessionStatusBody(
                systemEventEvent('2'),
                buf, 0);

        final Map<String, String> tags = parseTags(buf, 0, len);
        assertThat(tags).containsEntry("35", "h");
        assertThat(tags).containsEntry("340", "2");
    }

    @Test
    void frameForSessionAddsHeaderAndChecksum() {
        final int bodyLen = plugin.encodeSecurityStatusBody(
                securityStatusEvent(7, 1L, 17),
                buf, 0);

        final byte[] outBuf = new byte[2048];
        final int framedLen = plugin.frameForSession(buf, 0, bodyLen, SUBSCRIBER, outBuf, 0);
        final Map<String, String> tags = parseTags(outBuf, 0, framedLen);

        assertThat(tags).containsEntry("8", "FIX.4.4");
        assertThat(tags).containsKey("9");
        assertThat(tags).containsEntry("35", "f");
        assertThat(tags).containsEntry("49", "MARKET");
        assertThat(tags).containsEntry("56", "CLIENT-A");
        assertThat(tags).containsEntry("34", "1");
        assertThat(tags).containsKey("10");
        assertThat(tags.get("10")).matches("\\d{3}");
    }

    @Test
    void msgSeqNumIncrementsAcrossFrames() {
        final int bodyLen = plugin.encodeTradingSessionStatusBody(systemEventEvent('2'), buf, 0);
        final byte[] outBuf = new byte[2048];

        plugin.frameForSession(buf, 0, bodyLen, SUBSCRIBER, outBuf, 0);
        plugin.frameForSession(buf, 0, bodyLen, SUBSCRIBER, outBuf, 0);
        final int framed = plugin.frameForSession(buf, 0, bodyLen, SUBSCRIBER, outBuf, 0);

        final Map<String, String> tags = parseTags(outBuf, 0, framed);
        assertThat(tags).containsEntry("34", "3");
    }

    @Test
    void parseDialectMdReqExtensionsReturnsNullForStandardDialect() {
        assertThat(plugin.parseDialectMdReqExtensions(SUBSCRIBER, null)).isNull();
    }

    @Test
    void encodeMdRequestRejectEmits35YWithMappedReason() {
        final byte[] outBuf = new byte[256];
        final int len = plugin.encodeMdRequestReject(
                SUBSCRIBER, MdRejectReason.UNKNOWN_SYMBOL, "REQ-9", outBuf, 0);

        final Map<String, String> tags = parseTags(outBuf, 0, len);
        assertThat(tags).containsEntry("35", "Y");
        assertThat(tags).containsEntry("262", "REQ-9");
        assertThat(tags).containsEntry("281", "0");
        assertThat(tags).containsEntry("58", "Unknown instrument");
    }

    private static IncrementalRefreshEvent event(final int instrumentId, final long rptSeq, final int[][] entries) {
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

    private static SnapshotEvent snapshotEvent(
            final int instrumentId, final long rptSeq, final long[][] bids, final long[][] asks) {
        return snapshotEvent(instrumentId, rptSeq, bids, asks, java.util.OptionalInt.empty());
    }

    private static SnapshotEvent snapshotEvent(
            final int instrumentId, final long rptSeq, final long[][] bids, final long[][] asks,
            final java.util.OptionalInt haltStatusArg) {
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
            @Override public java.util.OptionalInt haltStatus() { return haltStatusArg; }
            @Override public Object pluginLocalState() { return null; }
        };
    }

    private static TradePrintEvent tradeEvent(final int instrumentId, final long rptSeq, final FillEvent fill) {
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
        return securityStatusEvent(instrumentId, rptSeq, status, 0);
    }

    private static SecurityStatusEvent securityStatusEvent(
            final int instrumentId, final long rptSeq, final int status, final int haltReason) {
        return new SecurityStatusEvent() {
            @Override public int instrumentId() { return instrumentId; }
            @Override public CharSequence symbol() { return "INST-" + instrumentId; }
            @Override public long rptSeq() { return rptSeq; }
            @Override public int tradingStatus() { return status; }
            @Override public int haltReason() { return haltReason; }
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

    private static Map<String, String> parseTags(final byte[] buf, final int offset, final int length) {
        final Map<String, String> result = new HashMap<>();
        int i = offset;
        final int end = offset + length;
        while (i < end) {
            int eq = i;
            while (eq < end && buf[eq] != '=') {
                eq++;
            }
            int soh = eq + 1;
            while (soh < end && buf[soh] != SOH) {
                soh++;
            }
            final String tag = new String(buf, i, eq - i, StandardCharsets.US_ASCII);
            final String value = new String(buf, eq + 1, soh - eq - 1, StandardCharsets.US_ASCII);
            result.putIfAbsent(tag, value);
            i = soh + 1;
        }
        return result;
    }
}
