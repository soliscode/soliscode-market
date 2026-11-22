/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.fixmd;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalInt;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;
import com.soliscode.market.api.FillEvent;
import com.soliscode.market.api.fixmd.spi.events.HaltContext;
import com.soliscode.market.api.fixmd.spi.events.IncrementalRefreshEvent;
import com.soliscode.market.api.fixmd.spi.events.SecurityStatusEvent;
import com.soliscode.market.api.fixmd.spi.events.SnapshotEvent;
import com.soliscode.market.api.fixmd.spi.events.TradePrintEvent;
import com.soliscode.market.api.fixmd.spi.events.TradingSessionStatusEvent;
import com.soliscode.market.marketdata.fixmd.MdArtioFixFramer;
import com.soliscode.market.marketdata.fixmd.plugins.fix44standard.Fix44StandardPlugin;
import com.soliscode.market.session.artiogen.decoder.MarketDataIncrementalRefreshDecoder;
import com.soliscode.market.session.artiogen.decoder.MarketDataSnapshotFullRefreshDecoder;
import com.soliscode.market.session.artiogen.decoder.SecurityStatusDecoder;
import com.soliscode.market.session.artiogen.decoder.TradingSessionStatusDecoder;

import uk.co.real_logic.artio.util.MutableAsciiBuffer;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0215 — the `fix.4.4.standard` market-data dialect is readable by a **stock FIX 4.4
/// decoder**: each message the plugin encodes is framed and then decoded with the decoders
/// Artio generates from the FIX 4.4 dictionary (whose `35=W`, `35=X`, `35=f` and `35=h`
/// definitions are the standard ones), with validation on.
///
/// - Without a sequence number the messages validate with no error: nothing in them is outside
///   FIX 4.4.
/// - With one, the message carries `RptSeq (83)` at message level, the dialect's single
///   documented extension. FIX 4.4 does not list that field for these messages, but this decoder
///   does not object to it (83 is a FIX 4.4 field, used elsewhere) and reads every other field
///   exactly as before. A stricter decoder may flag the tag; none needs it to read the book.
///
/// The test sits in `market-app` because it needs both the market-data plugin and the generated
/// FIX 4.4 codecs, which no lower module has together.
@Tag("unit")
class Fix44MarketDataStockDecoderConformanceTest {

    private static final int TAG_RPT_SEQ = 83;
    private static final byte[] SENDER = "MARKET".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] TARGET = "CLIENT".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] MD_REQ_ID = "REQ-1".getBytes(StandardCharsets.US_ASCII);

    private final Fix44StandardPlugin plugin = new Fix44StandardPlugin();
    private final MdArtioFixFramer framer = new MdArtioFixFramer(8 * 1024);
    private final byte[] body = new byte[4 * 1024];

    // ---------------------------------------------------------------- 35=X book update

    @Test
    @DisplayName("incremental refresh without a sequence validates and every entry names its instrument")
    void incrementalRefreshWithoutASequenceValidatesAndEveryEntryNamesItsInstrument() {
        MarketDataIncrementalRefreshDecoder decoder = decodeIncremental(
                plugin.encodeIncrementalRefreshBody(delta(0L), body, 0));

        assertThat(decoder.validate()).as("invalid tag %d, reason %d", decoder.invalidTagId(),
                decoder.rejectReason()).isTrue();
        assertThat(decoder.mDReqIDAsString()).isEqualTo("REQ-1");
        assertThat(entries(decoder)).containsExactly(
                "279=0 269=0 55=AAPL 270=100.5 271=50",
                "279=2 269=1 55=AAPL 270=101 271=25");
    }

    @Test
    @DisplayName("incremental refresh with a sequence is still accepted and read in full")
    void incrementalRefreshWithASequenceIsStillAcceptedAndReadInFull() {
        int length = plugin.encodeIncrementalRefreshBody(delta(1234L), body, 0);
        assertThat(new String(body, 0, length, StandardCharsets.US_ASCII))
                .contains("\u0001" + TAG_RPT_SEQ + "=1234\u0001");
        MarketDataIncrementalRefreshDecoder decoder = decodeIncremental(length);

        assertThat(decoder.validate()).as("invalid tag %d, reason %d", decoder.invalidTagId(),
                decoder.rejectReason()).isTrue();
        assertThat(entries(decoder)).containsExactly(
                "279=0 269=0 55=AAPL 270=100.5 271=50",
                "279=2 269=1 55=AAPL 270=101 271=25");
    }

    // ---------------------------------------------------------------- 35=X trade print

    @Test
    @DisplayName("trade print validates as one new trade entry with its id")
    void tradePrintValidatesAsOneNewTradeEntryWithItsId() {
        MarketDataIncrementalRefreshDecoder decoder = decodeIncremental(
                plugin.encodeTradePrintBody(trade(777L), body, 0));

        assertThat(decoder.validate()).as("invalid tag %d, reason %d", decoder.invalidTagId(),
                decoder.rejectReason()).isTrue();
        List<String> seen = new ArrayList<>();
        for (final MarketDataIncrementalRefreshDecoder.MDEntriesGroupDecoder entry : decoder.mDEntriesGroupIterator()) {
            seen.add(entry.mDUpdateAction() + " " + entry.mDEntryType() + " " + entry.mDEntryIDAsString() + " "
                    + entry.symbolAsString() + " " + entry.mDEntryPx() + " " + entry.mDEntrySize());
        }
        assertThat(seen).containsExactly("0 2 777 AAPL 100.5 10");
    }

    // ---------------------------------------------------------------- 35=W snapshot

    @Test
    @DisplayName("snapshot without a sequence validates")
    void snapshotWithoutASequenceValidates() {
        MarketDataSnapshotFullRefreshDecoder decoder = decodeSnapshot(
                plugin.encodeSnapshotFullRefreshBody(snapshot(0L), body, 0));

        assertThat(decoder.validate()).as("invalid tag %d, reason %d", decoder.invalidTagId(),
                decoder.rejectReason()).isTrue();
        assertThat(decoder.symbolAsString()).isEqualTo("AAPL");
        assertThat(decoder.mDReqIDAsString()).isEqualTo("REQ-1");
        List<String> seen = new ArrayList<>();
        for (final MarketDataSnapshotFullRefreshDecoder.MDEntriesGroupDecoder entry
                : decoder.mDEntriesGroupIterator()) {
            seen.add(entry.mDEntryType() + " " + entry.mDEntryPx() + " " + entry.mDEntrySize());
        }
        assertThat(seen).containsExactly("0 99.5 10", "0 99 5", "1 100.5 8");
    }

    @Test
    @DisplayName("snapshot with the last trade validates and the trade is its final entry")
    void snapshotWithTheLastTradeValidatesAndTheTradeIsItsFinalEntry() {
        // T-0216: a subscriber that asked for trades gets the last one as an MDEntryType=2 entry.
        MarketDataSnapshotFullRefreshDecoder decoder = decodeSnapshot(
                plugin.encodeSnapshotFullRefreshBody(snapshot(200L, 777L), body, 0));

        assertThat(decoder.validate()).as("invalid tag %d, reason %d", decoder.invalidTagId(),
                decoder.rejectReason()).isTrue();
        List<String> seen = new ArrayList<>();
        for (final MarketDataSnapshotFullRefreshDecoder.MDEntriesGroupDecoder entry
                : decoder.mDEntriesGroupIterator()) {
            seen.add(entry.mDEntryType() + " " + entry.mDEntryPx() + " " + entry.mDEntrySize());
        }
        assertThat(seen).containsExactly("0 99.5 10", "0 99 5", "1 100.5 8", "2 100 7");
    }

    @Test
    @DisplayName("snapshot with a sequence is still accepted and read in full")
    void snapshotWithASequenceIsStillAcceptedAndReadInFull() {
        int length = plugin.encodeSnapshotFullRefreshBody(snapshot(200L), body, 0);
        assertThat(new String(body, 0, length, StandardCharsets.US_ASCII))
                .contains("\u0001" + TAG_RPT_SEQ + "=200\u0001");
        MarketDataSnapshotFullRefreshDecoder decoder = decodeSnapshot(length);

        assertThat(decoder.validate()).as("invalid tag %d, reason %d", decoder.invalidTagId(),
                decoder.rejectReason()).isTrue();
        assertThat(decoder.symbolAsString()).isEqualTo("AAPL");
        assertThat(decoder.noMDEntriesGroupCounter()).isEqualTo(3);
    }

    // ---------------------------------------------------------------- 35=f and 35=h

    @Test
    @DisplayName("security status without a sequence validates")
    void securityStatusWithoutASequenceValidates() {
        int length = plugin.encodeSecurityStatusBody(status(0L), body, 0);
        frame(length, false);
        SecurityStatusDecoder decoder = new SecurityStatusDecoder();
        decoder.decode(new MutableAsciiBuffer(framer.buffer()), framer.frameOffset(), framer.frameLength());

        assertThat(decoder.validate()).as("invalid tag %d, reason %d", decoder.invalidTagId(),
                decoder.rejectReason()).isTrue();
        assertThat(decoder.symbolAsString()).isEqualTo("AAPL");
        assertThat(decoder.securityTradingStatus()).isEqualTo(2);
    }

    @Test
    @DisplayName("trading session status validates with its required session id")
    void tradingSessionStatusValidatesWithItsRequiredSessionId() {
        int length = plugin.encodeTradingSessionStatusBody(sessionStatus(), body, 0);
        frame(length, false);
        TradingSessionStatusDecoder decoder = new TradingSessionStatusDecoder();
        decoder.decode(new MutableAsciiBuffer(framer.buffer()), framer.frameOffset(), framer.frameLength());

        assertThat(decoder.validate()).as("invalid tag %d, reason %d", decoder.invalidTagId(),
                decoder.rejectReason()).isTrue();
        assertThat(decoder.tradingSessionIDAsString()).isEqualTo("1");
        assertThat(decoder.tradSesStatus()).isEqualTo(2);
    }

    // ---------------------------------------------------------------- helpers

    private MarketDataIncrementalRefreshDecoder decodeIncremental(final int bodyLength) {
        frame(bodyLength, true);
        MarketDataIncrementalRefreshDecoder decoder = new MarketDataIncrementalRefreshDecoder();
        decoder.decode(new MutableAsciiBuffer(framer.buffer()), framer.frameOffset(), framer.frameLength());
        return decoder;
    }

    private MarketDataSnapshotFullRefreshDecoder decodeSnapshot(final int bodyLength) {
        frame(bodyLength, true);
        MarketDataSnapshotFullRefreshDecoder decoder = new MarketDataSnapshotFullRefreshDecoder();
        decoder.decode(new MutableAsciiBuffer(framer.buffer()), framer.frameOffset(), framer.frameLength());
        return decoder;
    }

    /// Frames the body in `body` as the venue does: header, the subscriber's MDReqID spliced in
    /// where the plugin says (when the message carries one), trailer.
    private void frame(final int bodyLength, final boolean withMdReqId) {
        assertThat(bodyLength).isPositive();
        int splice = withMdReqId ? plugin.lastMdReqIdSpliceOffset() : -1;
        framer.frame(body, 0, bodyLength, MD_REQ_ID, 0, withMdReqId ? MD_REQ_ID.length : 0, splice,
                SENDER, 0, SENDER.length, TARGET, 0, TARGET.length, 1, 1_767_225_600_000L);
    }

    private static List<String> entries(final MarketDataIncrementalRefreshDecoder decoder) {
        List<String> seen = new ArrayList<>();
        for (final MarketDataIncrementalRefreshDecoder.MDEntriesGroupDecoder entry : decoder.mDEntriesGroupIterator()) {
            seen.add("279=" + entry.mDUpdateAction() + " 269=" + entry.mDEntryType()
                    + " 55=" + entry.symbolAsString() + " 270=" + entry.mDEntryPx() + " 271=" + entry.mDEntrySize());
        }
        return seen;
    }

    private static IncrementalRefreshEvent delta(final long rptSeq) {
        // {side, updateAction, price, quantity}
        final long[][] entries = {{0, 0, 100_500_000_000L, 50}, {1, 2, 101_000_000_000L, 25}};
        return new IncrementalRefreshEvent() {
            @Override public int instrumentId() { return 1; }
            @Override public CharSequence symbol() { return "AAPL"; }
            @Override public long rptSeq() { return rptSeq; }
            @Override public BookDelta delta() {
                return new BookDelta() {
                    @Override public long sequenceNumber() { return rptSeq; }
                    @Override public int instrumentId() { return 1; }
                    @Override public int entryCount() { return entries.length; }
                    @Override public int side(final int i) { return (int) entries[i][0]; }
                    @Override public int updateAction(final int i) { return (int) entries[i][1]; }
                    @Override public long price(final int i) { return entries[i][2]; }
                    @Override public long quantity(final int i) { return entries[i][3]; }
                    @Override public int orderCount(final int i) { return 0; }
                };
            }
            @Override public long sendingTimeNanos() { return 0L; }
            @Override public @Nullable Object pluginLocalState() { return null; }
        };
    }

    private static SnapshotEvent snapshot(final long rptSeq) {
        return snapshot(rptSeq, 0L);
    }

    private static SnapshotEvent snapshot(final long rptSeq, final long lastTradeId) {
        final long[][] bids = {{99_500_000_000L, 10}, {99_000_000_000L, 5}};
        final long[][] asks = {{100_500_000_000L, 8}};
        return new SnapshotEvent() {
            @Override public int instrumentId() { return 1; }
            @Override public CharSequence symbol() { return "AAPL"; }
            @Override public long rptSeq() { return rptSeq; }
            @Override public BookChanged depth() {
                return new BookChanged() {
                    @Override public int instrumentId() { return 1; }
                    @Override public int bidLevelCount() { return bids.length; }
                    @Override public int askLevelCount() { return asks.length; }
                    @Override public long bidPrice(final int i) { return bids[i][0]; }
                    @Override public long bidQuantity(final int i) { return bids[i][1]; }
                    @Override public long askPrice(final int i) { return asks[i][0]; }
                    @Override public long askQuantity(final int i) { return asks[i][1]; }
                };
            }
            @Override public long sendingTimeNanos() { return 0L; }
            @Override public OptionalInt haltStatus() { return OptionalInt.of(2); }
            @Override public @Nullable Object pluginLocalState() { return null; }
            @Override public long lastTradeId() { return lastTradeId; }
            @Override public long lastTradePrice() { return 100_000_000_000L; }
            @Override public long lastTradeQuantity() { return 7L; }
        };
    }

    private static TradePrintEvent trade(final long tradeId) {
        return new TradePrintEvent() {
            @Override public int instrumentId() { return 1; }
            @Override public CharSequence symbol() { return "AAPL"; }
            @Override public long rptSeq() { return tradeId; }
            @Override public FillEvent fill() { throw new UnsupportedOperationException("primitives only"); }
            @Override public long price() { return 100_500_000_000L; }
            @Override public long quantity() { return 10L; }
            @Override public long sendingTimeNanos() { return 0L; }
            @Override public @Nullable Object pluginLocalState() { return null; }
        };
    }

    private static SecurityStatusEvent status(final long rptSeq) {
        return new SecurityStatusEvent() {
            @Override public int instrumentId() { return 1; }
            @Override public CharSequence symbol() { return "AAPL"; }
            @Override public long rptSeq() { return rptSeq; }
            @Override public int tradingStatus() { return 2; }
            @Override public @Nullable HaltContext halt() { return null; }
            @Override public long sendingTimeNanos() { return 0L; }
            @Override public @Nullable Object pluginLocalState() { return null; }
        };
    }

    private static TradingSessionStatusEvent sessionStatus() {
        return new TradingSessionStatusEvent() {
            @Override public long sendingTimeNanos() { return 0L; }
            @Override public char tradSesStatus() { return '2'; }
            @Override public long pluginLocalState() { return 0L; }
        };
    }
}
