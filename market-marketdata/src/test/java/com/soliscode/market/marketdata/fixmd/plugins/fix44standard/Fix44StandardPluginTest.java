/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd.plugins.fix44standard;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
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
    void incrementalRefreshBodyEmitsSymbolAndDecimalPrice() {
        final int len = plugin.encodeIncrementalRefreshBody(
                event(42, 100L, new long[][] {
                        { 0, 0, 100_500_000_000L, 50 },
                        { 1, 1, 101_000_000_000L, 25 },
                }), buf, 0);

        final Map<String, String> tags = parseTags(buf, 0, len);
        assertThat(tags).containsEntry("35", "X");
        assertThat(tags).containsEntry("55", "INST-42");
        assertThat(tags).containsEntry("83", "100");
        assertThat(tags).containsEntry("268", "2");
        assertThat(tags).containsEntry("270", "100.5");
        // Per FIX 4.4, each NoMDEntries entry on 35=X starts with MDUpdateAction (279).
        // parseTags keeps the first occurrence — the test data's first entry has updateAction=0.
        assertThat(tags).containsEntry("279", "0");
    }

    @Test
    void snapshotFullRefreshAggregatesBidsAndAsks() {
        final int len = plugin.encodeSnapshotFullRefreshBody(
                snapshotEvent(7, 200L, new long[][] { { 99_500_000_000L, 10 }, { 99_000_000_000L, 5 } },
                        new long[][] { { 100_500_000_000L, 8 } }),
                buf, 0);

        final Map<String, String> tags = parseTags(buf, 0, len);
        assertThat(tags).containsEntry("35", "W");
        assertThat(tags).containsEntry("55", "INST-7");
        assertThat(tags).containsEntry("83", "200");
        assertThat(tags).containsEntry("268", "3");
        assertThat(tags).containsEntry("270", "99.5");
    }

    @Test
    void tradePrintBodyEmitsTradeEntry() {
        final FillEvent fill = new FillEvent(
                1L, 99L, 11, 7, 0, 100_500_000_000L, 10L, 20260519L);
        final int len = plugin.encodeTradePrintBody(
                tradeEvent(7, 300L, fill), buf, 0);

        final Map<String, String> tags = parseTags(buf, 0, len);
        assertThat(tags).containsEntry("35", "X");
        assertThat(tags).containsEntry("55", "INST-7");
        assertThat(tags).containsEntry("268", "1");
        assertThat(tags).containsEntry("269", "2");
        assertThat(tags).containsEntry("270", "100.5");
        assertThat(tags).containsEntry("271", "10");
    }

    // ------------------------------------------------------------------
    // T-0215 — the exact FIX 4.4 layout of each body
    // ------------------------------------------------------------------

    @Test
    @DisplayName("incremental refresh puts the instrument inside each entry after action and type")
    void incrementalRefreshPutsTheInstrumentInsideEachEntryAfterActionAndType() {
        final int len = plugin.encodeIncrementalRefreshBody(
                event(42, 100L, new long[][] {
                        { 0, 0, 100_500_000_000L, 50 },
                        { 1, 1, 101_000_000_000L, 25 },
                }), buf, 0);

        assertThat(text(len)).isEqualTo("35=X|83=100|268=2|"
                + "279=0|269=0|55=INST-42|270=100.5|271=50|"
                + "279=1|269=1|55=INST-42|270=101|271=25|");
    }

    @Test
    @DisplayName("incremental refresh with no sequence carries no rpt seq")
    void incrementalRefreshWithNoSequenceCarriesNoRptSeq() {
        final int len = plugin.encodeIncrementalRefreshBody(
                event(42, 0L, new long[][] {{ 0, 0, 100_000_000_000L, 5 }}), buf, 0);

        assertThat(text(len)).isEqualTo("35=X|268=1|279=0|269=0|55=INST-42|270=100|271=5|");
    }

    @Test
    @DisplayName("trade print is one new trade entry with the trade id as entry id and no rpt seq")
    void tradePrintIsOneNewTradeEntryWithTheTradeIdAsEntryIdAndNoRptSeq() {
        final FillEvent fill = new FillEvent(1L, 99L, 11, 7, 0, 100_500_000_000L, 10L, 20260519L);

        final int len = plugin.encodeTradePrintBody(tradeEvent(7, 300L, fill), buf, 0);

        // 300 is the venue trade id: it is the entry's MDEntryID (278), not a RptSeq (83).
        assertThat(text(len)).isEqualTo("35=X|268=1|279=0|269=2|278=300|55=INST-7|270=100.5|271=10|");
    }

    @Test
    @DisplayName("rfq trade print carries the mark after the size as md mkt")
    void rfqTradePrintCarriesTheMarkAfterTheSizeAsMdMkt() {
        // T-0307 (ADR 049 §8): MDMkt (275), the default mark.
        final int len = plugin.encodeTradePrintBody(markedTradeEvent(7, 900L, 275, "RFQ"), buf, 0);

        assertThat(text(len)).isEqualTo("35=X|268=1|279=0|269=2|278=900|55=INST-7|270=100.5|271=10|275=RFQ|");
    }

    @Test
    @DisplayName("rfq trade print carries the mark as trading session sub id")
    void rfqTradePrintCarriesTheMarkAsTradingSessionSubId() {
        final int len = plugin.encodeTradePrintBody(markedTradeEvent(7, 900L, 625, "NEG"), buf, 0);

        assertThat(text(len)).isEqualTo("35=X|268=1|279=0|269=2|278=900|55=INST-7|270=100.5|271=10|625=NEG|");
    }

    @Test
    @DisplayName("rfq trade print carries the mark as trade condition")
    void rfqTradePrintCarriesTheMarkAsTradeCondition() {
        final int len = plugin.encodeTradePrintBody(markedTradeEvent(7, 900L, 277, "R"), buf, 0);

        assertThat(text(len)).isEqualTo("35=X|268=1|279=0|269=2|278=900|55=INST-7|270=100.5|271=10|277=R|");
    }

    @Test
    @DisplayName("rfq trade print with no mark is an ordinary trade entry")
    void rfqTradePrintWithNoMarkIsAnOrdinaryTradeEntry() {
        final int len = plugin.encodeTradePrintBody(markedTradeEvent(7, 900L, 0, ""), buf, 0);

        assertThat(text(len)).isEqualTo("35=X|268=1|279=0|269=2|278=900|55=INST-7|270=100.5|271=10|");
    }

    @Test
    @DisplayName("snapshot last trade entry carries the rfq mark")
    void snapshotLastTradeEntryCarriesTheRfqMark() {
        // T-0307: a snapshot whose last trade was an RFQ trade marks its trade entry.
        final int len = plugin.encodeSnapshotFullRefreshBody(
                withMarkedLastTrade(snapshotEvent(7, 200L,
                        new long[][] { { 99_500_000_000L, 10 } }, new long[][] {}), 275, "RFQ"),
                buf, 0);

        assertThat(text(len)).isEqualTo(
                "35=W|83=200|55=INST-7|268=2|269=0|270=99.5|271=10|269=2|270=100|271=5|275=RFQ|");
    }

    @Test
    @DisplayName("snapshot last trade entry with no mark is unchanged")
    void snapshotLastTradeEntryWithNoMarkIsUnchanged() {
        final int len = plugin.encodeSnapshotFullRefreshBody(
                withMarkedLastTrade(snapshotEvent(7, 200L, new long[][] {}, new long[][] {}), 0, ""),
                buf, 0);

        assertThat(text(len)).isEqualTo("35=W|83=200|55=INST-7|268=1|269=2|270=100|271=5|");
    }

    @Test
    @DisplayName("snapshot carries book levels only even when the event reports a halt")
    void snapshotCarriesBookLevelsOnlyEvenWhenTheEventReportsAHalt() {
        // The instrument's trading status is sent as a SecurityStatus (35=f); FIX 4.4 has no
        // snapshot entry for it.
        final int len = plugin.encodeSnapshotFullRefreshBody(
                snapshotEvent(7, 200L,
                        new long[][] { { 99_500_000_000L, 10 } },
                        new long[][] { { 100_500_000_000L, 8 } },
                        java.util.OptionalInt.of(2)),
                buf, 0);

        assertThat(text(len)).isEqualTo("35=W|83=200|55=INST-7|268=2|269=0|270=99.5|271=10|269=1|270=100.5|271=8|");
    }

    @Test
    @DisplayName("snapshot ends with the last trade when the subscriber asked for trades")
    void snapshotEndsWithTheLastTradeWhenTheSubscriberAskedForTrades() {
        // T-0216. No trade id: FIX 4.4 has no MDEntryID in a snapshot entry.
        final int len = plugin.encodeSnapshotFullRefreshBody(
                withLastTrade(snapshotEvent(7, 200L,
                        new long[][] { { 99_500_000_000L, 10 } }, new long[][] { { 100_500_000_000L, 8 } }), true),
                buf, 0);

        assertThat(text(len)).isEqualTo(
                "35=W|83=200|55=INST-7|268=3|269=0|270=99.5|271=10|269=1|270=100.5|271=8|269=2|270=100|271=5|");
    }

    @Test
    @DisplayName("trades only snapshot has the trade and no levels")
    void tradesOnlySnapshotHasTheTradeAndNoLevels() {
        final int len = plugin.encodeSnapshotFullRefreshBody(
                withLastTrade(snapshotEvent(7, 200L,
                        new long[][] { { 99_500_000_000L, 10 } }, new long[][] { { 100_500_000_000L, 8 } }), false),
                buf, 0);

        assertThat(text(len)).isEqualTo("35=W|83=200|55=INST-7|268=1|269=2|270=100|271=5|");
    }

    @Test
    @DisplayName("empty book snapshot has no entries")
    void emptyBookSnapshotHasNoEntries() {
        final int len = plugin.encodeSnapshotFullRefreshBody(
                snapshotEvent(7, 200L, new long[][] {}, new long[][] {}), buf, 0);

        assertThat(text(len)).isEqualTo("35=W|83=200|55=INST-7|268=0|");
    }

    @Test
    @DisplayName("trading session status carries the required session id")
    void tradingSessionStatusCarriesTheRequiredSessionId() {
        final int len = plugin.encodeTradingSessionStatusBody(systemEventEvent('2'), buf, 0);

        assertThat(text(len)).isEqualTo("35=h|336=1|340=2|");
    }

    @Test
    @DisplayName("security status layout")
    void securityStatusLayout() {
        final int len = plugin.encodeSecurityStatusBody(securityStatusEvent(7, 400L, 2), buf, 0);

        assertThat(text(len)).isEqualTo("35=f|83=400|55=INST-7|326=2|");
    }

    private String text(final int length) {
        return new String(buf, 0, length, java.nio.charset.StandardCharsets.US_ASCII).replace('\u0001', '|');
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

    // T-0121 Step 5: the `frameForSession` SPI method retires. Wire-byte
    // header/trailer behaviour is now owned by `MdArtioFixFramer` and
    // covered by `MdArtioFixWriterTest` + `MdArtioProductionWiringIT`.
    // `msgSeqNumIncrementsAcrossFrames` likewise moves to the Artio
    // writer layer where `Session.lastSentMsgSeqNum() + 1` drives the
    // counter.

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

    @Test
    @DisplayName("encode md request reject uses a fix 44 reason for each canonical reason or leaves it out")
    void encodeMdRequestRejectUsesAFix44ReasonForEachCanonicalReasonOrLeavesItOut() {
        // T-0217: 281 is one character from the FIX 4.4 set; where none fits it is omitted.
        assertThat(rejectTags(MdRejectReason.UNAUTHORIZED)).containsEntry("281", "0");
        assertThat(rejectTags(MdRejectReason.DUPLICATE_MDREQID)).containsEntry("281", "1");
        assertThat(rejectTags(MdRejectReason.SUBSCRIPTION_LIMIT_EXCEEDED)).containsEntry("281", "2");
        assertThat(rejectTags(MdRejectReason.FEATURE_NOT_ENABLED))
                .doesNotContainKey("281")
                .containsEntry("58", "Feature not enabled");
    }

    private Map<String, String> rejectTags(final MdRejectReason reason) {
        final byte[] outBuf = new byte[256];
        final int len = plugin.encodeMdRequestReject(SUBSCRIBER, reason, "REQ-9", outBuf, 0);
        return parseTags(outBuf, 0, len);
    }

    private static IncrementalRefreshEvent event(final int instrumentId, final long rptSeq, final long[][] entries) {
        return new IncrementalRefreshEvent() {
            @Override public int instrumentId() { return instrumentId; }
            @Override public CharSequence symbol() { return "INST-" + instrumentId; }
            @Override public long rptSeq() { return rptSeq; }
            @Override public BookDelta delta() {
                return new BookDelta() {
                    @Override public long sequenceNumber() { return rptSeq; }
                    @Override public int instrumentId() { return instrumentId; }
                    @Override public int entryCount() { return entries.length; }
                    @Override public int side(final int i) { return (int) entries[i][0]; }
                    @Override public int updateAction(final int i) { return (int) entries[i][1]; }
                    @Override public long price(final int i) { return entries[i][2]; }
                    @Override public long quantity(final int i) { return entries[i][3]; }
                    @Override public int orderCount(final int i) { return 0; }
                };
            }
            @Override public long sendingTimeNanos() { return 0L; }
            @Override public Object pluginLocalState() { return null; }
        };
    }

    /// `base` with a last trade (id 777, 100 x 5), with or without the book's levels.
    private static SnapshotEvent withLastTrade(final SnapshotEvent base, final boolean book) {
        return new SnapshotEvent() {
            @Override public int instrumentId() { return base.instrumentId(); }
            @Override public CharSequence symbol() { return base.symbol(); }
            @Override public long rptSeq() { return base.rptSeq(); }
            @Override public BookChanged depth() { return base.depth(); }
            @Override public long sendingTimeNanos() { return 0L; }
            @Override public java.util.OptionalInt haltStatus() { return base.haltStatus(); }
            @Override public Object pluginLocalState() { return null; }
            @Override public long lastTradeId() { return 777L; }
            @Override public long lastTradePrice() { return 100_000_000_000L; }
            @Override public long lastTradeQuantity() { return 5L; }
            @Override public boolean includesBook() { return book; }
        };
    }

    /// `base` with a last trade (id 777, 100 x 5) marked `tag=value`.
    private static SnapshotEvent withMarkedLastTrade(final SnapshotEvent base, final int tag, final String value) {
        final SnapshotEvent trade = withLastTrade(base, true);
        return new SnapshotEvent() {
            @Override public int instrumentId() { return trade.instrumentId(); }
            @Override public CharSequence symbol() { return trade.symbol(); }
            @Override public long rptSeq() { return trade.rptSeq(); }
            @Override public BookChanged depth() { return trade.depth(); }
            @Override public long sendingTimeNanos() { return 0L; }
            @Override public java.util.OptionalInt haltStatus() { return trade.haltStatus(); }
            @Override public Object pluginLocalState() { return null; }
            @Override public long lastTradeId() { return trade.lastTradeId(); }
            @Override public long lastTradePrice() { return trade.lastTradePrice(); }
            @Override public long lastTradeQuantity() { return trade.lastTradeQuantity(); }
            @Override public int lastTradeMarkTag() { return tag; }
            @Override public CharSequence lastTradeMarkValue() { return value; }
        };
    }

    /// An RFQ trade print (100.5 x 10) marked `tag=value`.
    private static TradePrintEvent markedTradeEvent(final int instrumentId, final long tradeId,
                                                    final int tag, final String value) {
        return new TradePrintEvent() {
            @Override public int instrumentId() { return instrumentId; }
            @Override public CharSequence symbol() { return "INST-" + instrumentId; }
            @Override public long rptSeq() { return tradeId; }
            @Override public long tradeId() { return tradeId; }
            @Override public long price() { return 100_500_000_000L; }
            @Override public long quantity() { return 10L; }
            @Override public FillEvent fill() { return new FillEvent(0L, 0L, 0, 0, 0, 0L, 0L, 0L); }
            @Override public long sendingTimeNanos() { return 0L; }
            @Override public int markTag() { return tag; }
            @Override public CharSequence markValue() { return value; }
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
