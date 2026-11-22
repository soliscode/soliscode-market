/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd.plugins.fix50sp2standard;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.OptionalInt;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;
import com.soliscode.market.api.FillEvent;
import com.soliscode.market.api.fixmd.spi.events.IncrementalRefreshEvent;
import com.soliscode.market.api.fixmd.spi.events.SnapshotEvent;
import com.soliscode.market.api.fixmd.spi.events.TradePrintEvent;
import com.soliscode.market.marketdata.fixmd.plugins.fix44standard.Fix44StandardPlugin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0034 — verifies the FIX 5.0 SP2 plugin's FIXT.1.1 identity and that it
/// shares the version-stable MD body encoding with the FIX 4.4 plugin: the
/// `35=W` / `35=X` body bytes are byte-identical (the version difference is
/// header-only, owned by the framer).
final class Fix50Sp2StandardPluginTest {

    @Test
    void manifestReportsFixt11AndFix50Sp2ApplVerId() {
        final Fix50Sp2StandardPlugin plugin = new Fix50Sp2StandardPlugin();
        assertThat(plugin.manifest().formatId()).isEqualTo("fix.5.0sp2.standard");
        assertThat(plugin.manifest().beginString()).isEqualTo("FIXT.1.1");
        assertThat(plugin.manifest().applVerId()).contains("9"); // FIX.5.0SP2
        assertThat(plugin.manifest().extendsBase()).isEmpty();
    }

    @Test
    void snapshotBodyIsByteIdenticalToFix44() {
        final SnapshotEvent snap = snapshot();
        final byte[] v44 = new byte[2048];
        final byte[] v50 = new byte[2048];
        final int n44 = new Fix44StandardPlugin().encodeSnapshotFullRefreshBody(snap, v44, 0);
        final int n50 = new Fix50Sp2StandardPlugin().encodeSnapshotFullRefreshBody(snap, v50, 0);
        assertThat(n50).isEqualTo(n44);
        assertThat(Arrays.copyOf(v50, n50)).isEqualTo(Arrays.copyOf(v44, n44));
    }

    @Test
    void incrementalBodyIsByteIdenticalToFix44() {
        final IncrementalRefreshEvent inc = incremental();
        final byte[] v44 = new byte[2048];
        final byte[] v50 = new byte[2048];
        final int n44 = new Fix44StandardPlugin().encodeIncrementalRefreshBody(inc, v44, 0);
        final int n50 = new Fix50Sp2StandardPlugin().encodeIncrementalRefreshBody(inc, v50, 0);
        assertThat(n50).isEqualTo(n44);
        assertThat(Arrays.copyOf(v50, n50)).isEqualTo(Arrays.copyOf(v44, n44));
        // And the splice offset (for 262=<mdReqId>) matches too.
        final Fix44StandardPlugin p44 = new Fix44StandardPlugin();
        final Fix50Sp2StandardPlugin p50 = new Fix50Sp2StandardPlugin();
        p44.encodeIncrementalRefreshBody(inc, v44, 0);
        p50.encodeIncrementalRefreshBody(inc, v50, 0);
        assertThat(p50.lastMdReqIdSpliceOffset()).isEqualTo(p44.lastMdReqIdSpliceOffset());
    }

    @Test
    @DisplayName("rfq trade print body carries the mark like fix 44")
    void rfqTradePrintBodyCarriesTheMarkLikeFix44() {
        // T-0307: the mark is in the shared body encoding.
        for (final int tag : new int[] {275, 625, 277, 0}) {
            final TradePrintEvent trade = rfqTrade(tag, tag == 0 ? "" : "RFQ");
            final byte[] v44 = new byte[2048];
            final byte[] v50 = new byte[2048];
            final int n44 = new Fix44StandardPlugin().encodeTradePrintBody(trade, v44, 0);
            final int n50 = new Fix50Sp2StandardPlugin().encodeTradePrintBody(trade, v50, 0);
            final String body = new String(v50, 0, n50, StandardCharsets.US_ASCII).replace('\u0001', '|');
            assertThat(Arrays.copyOf(v50, n50)).isEqualTo(Arrays.copyOf(v44, n44));
            if (tag == 0) {
                assertThat(body).endsWith("|271=10|");
            } else {
                assertThat(body).endsWith("|271=10|" + tag + "=RFQ|");
            }
        }
    }

    @Test
    @DisplayName("snapshot body last trade entry carries the rfq mark")
    void snapshotBodyLastTradeEntryCarriesTheRfqMark() {
        final SnapshotEvent base = snapshot();
        final SnapshotEvent snap = new SnapshotEvent() {
            @Override public int instrumentId() { return base.instrumentId(); }
            @Override public CharSequence symbol() { return base.symbol(); }
            @Override public long rptSeq() { return base.rptSeq(); }
            @Override public BookChanged depth() { return base.depth(); }
            @Override public long sendingTimeNanos() { return 0L; }
            @Override public OptionalInt haltStatus() { return OptionalInt.empty(); }
            @Override public Object pluginLocalState() { return null; }
            @Override public long lastTradeId() { return 5L; }
            @Override public long lastTradePrice() { return 100_000_000_000L; }
            @Override public long lastTradeQuantity() { return 3L; }
            @Override public int lastTradeMarkTag() { return 625; }
            @Override public CharSequence lastTradeMarkValue() { return "RFQ"; }
        };
        final byte[] out = new byte[2048];
        final int n = new Fix50Sp2StandardPlugin().encodeSnapshotFullRefreshBody(snap, out, 0);
        assertThat(new String(out, 0, n, StandardCharsets.US_ASCII).replace('\u0001', '|'))
                .endsWith("|269=2|270=100|271=3|625=RFQ|");
    }

    private static TradePrintEvent rfqTrade(final int tag, final String value) {
        return new TradePrintEvent() {
            @Override public int instrumentId() { return 7; }
            @Override public CharSequence symbol() { return "INST-7"; }
            @Override public long rptSeq() { return 900L; }
            @Override public long tradeId() { return 900L; }
            @Override public long price() { return 100_500_000_000L; }
            @Override public long quantity() { return 10L; }
            @Override public FillEvent fill() { return new FillEvent(0L, 0L, 0, 0, 0, 0L, 0L, 0L); }
            @Override public long sendingTimeNanos() { return 0L; }
            @Override public int markTag() { return tag; }
            @Override public CharSequence markValue() { return value; }
            @Override public Object pluginLocalState() { return null; }
        };
    }

    @Test
    void encodesApplicationMessageRequestAckBodyWithNoApplIDsGroup() {
        // T-0177: spec-accurate 35=BX — 35=BX | 1346 | 1347=0 | 1348 | NoApplIDs
        // group { 1355=RefApplID, 1182=from, 1183=to }.
        final byte[] reqId = "AR-7".getBytes(StandardCharsets.US_ASCII);
        final byte[] symbol = "AAPL".getBytes(StandardCharsets.US_ASCII);
        final byte[] out = new byte[128];
        final int n = Fix50Sp2StandardPlugin.encodeApplicationMessageRequestAck(
                reqId, 0, reqId.length, symbol, 0, symbol.length, 5L, 8L,
                Fix50Sp2StandardPlugin.APPL_RESPONSE_TYPE_REQUEST_PROCEEDING, out, 0);
        final String soh = String.valueOf((char) 0x01);
        assertThat(new String(out, 0, n, StandardCharsets.US_ASCII))
                .isEqualTo("35=BX" + soh + "1346=AR-7" + soh + "1347=0" + soh + "1348=0" + soh
                        + "1351=1" + soh + "1355=AAPL" + soh + "1182=5" + soh + "1183=8" + soh);
    }

    @Test
    void applicationMessageRequestAckCarriesNoDataResponseType() {
        final byte[] reqId = "X".getBytes(StandardCharsets.US_ASCII);
        final byte[] symbol = "MSFT".getBytes(StandardCharsets.US_ASCII);
        final byte[] out = new byte[128];
        final int n = Fix50Sp2StandardPlugin.encodeApplicationMessageRequestAck(
                reqId, 0, reqId.length, symbol, 0, symbol.length, 1L, 1L,
                Fix50Sp2StandardPlugin.APPL_RESPONSE_TYPE_NO_DATA, out, 0);
        assertThat(new String(out, 0, n, StandardCharsets.US_ASCII))
                .contains(String.valueOf((char) 0x01) + "1348=2" + (char) 0x01);
    }

    @Test
    void applicationMessageRequestAckRejectsOutOfRangeResponseType() {
        assertThatThrownBy(() -> Fix50Sp2StandardPlugin.encodeApplicationMessageRequestAck(
                new byte[] {(byte) 'A'}, 0, 1, new byte[] {(byte) 'S'}, 0, 1, 1L, 1L,
                10, new byte[64], 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void encodesApplicationMessageReportBody() {
        // T-0177: 35=BY — 35=BY | 1356=<reportId> | 1426=3 | NoApplIDs group
        // { 1355=RefApplID, 1357=ApplLastSeqNum }.
        final byte[] reportId = "RPT-3".getBytes(StandardCharsets.US_ASCII);
        final byte[] symbol = "AAPL".getBytes(StandardCharsets.US_ASCII);
        final byte[] out = new byte[128];
        final int n = Fix50Sp2StandardPlugin.encodeApplicationMessageReport(
                reportId, 0, reportId.length, symbol, 0, symbol.length, 8L, out, 0);
        final String soh = String.valueOf((char) 0x01);
        assertThat(new String(out, 0, n, StandardCharsets.US_ASCII))
                .isEqualTo("35=BY" + soh + "1356=RPT-3" + soh + "1426=3" + soh
                        + "1351=1" + soh + "1355=AAPL" + soh + "1357=8" + soh);
    }

    private static SnapshotEvent snapshot() {
        final BookChanged depth = new BookChanged() {
            @Override public long sequenceNumber() { return 7L; }
            @Override public int instrumentId() { return 42; }
            @Override public int bidLevelCount() { return 1; }
            @Override public int askLevelCount() { return 1; }
            @Override public long bidPrice(final int level) { return 99_5000L; }
            @Override public long bidQuantity(final int level) { return 10L; }
            @Override public long askPrice(final int level) { return 100_5000L; }
            @Override public long askQuantity(final int level) { return 8L; }
        };
        return new SnapshotEvent() {
            @Override public int instrumentId() { return 42; }
            @Override public CharSequence symbol() { return "INST-42"; }
            @Override public long rptSeq() { return 7L; }
            @Override public BookChanged depth() { return depth; }
            @Override public long sendingTimeNanos() { return 0L; }
            @Override public OptionalInt haltStatus() { return OptionalInt.empty(); }
            @Override public Object pluginLocalState() { return null; }
        };
    }

    private static IncrementalRefreshEvent incremental() {
        final BookDelta delta = new BookDelta() {
            @Override public long sequenceNumber() { return 8L; }
            @Override public int instrumentId() { return 42; }
            @Override public int entryCount() { return 1; }
            @Override public int side(final int i) { return 0; }
            @Override public int updateAction(final int i) { return 0; }
            @Override public long price(final int i) { return 100_5000L; }
            @Override public long quantity(final int i) { return 50L; }
            @Override public int orderCount(final int i) { return 0; }
        };
        return new IncrementalRefreshEvent() {
            @Override public int instrumentId() { return 42; }
            @Override public CharSequence symbol() { return "INST-42"; }
            @Override public long rptSeq() { return 8L; }
            @Override public BookDelta delta() { return delta; }
            @Override public long sendingTimeNanos() { return 0L; }
            @Override public Object pluginLocalState() { return null; }
        };
    }
}
