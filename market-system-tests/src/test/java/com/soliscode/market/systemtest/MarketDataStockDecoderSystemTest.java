/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.app.config.TradingScheduler;
import com.soliscode.market.session.artiogen.decoder.MarketDataIncrementalRefreshDecoder;
import com.soliscode.market.session.artiogen.decoder.MarketDataSnapshotFullRefreshDecoder;
import com.soliscode.market.session.artiogen.decoder.SecurityStatusDecoder;
import com.soliscode.market.test.IncrementalTopologyASystemTest;
import com.soliscode.market.test.fix.ArtioFixView;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import uk.co.real_logic.artio.builder.Encoder;
import uk.co.real_logic.artio.util.MutableAsciiBuffer;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0215 — the venue's FIX 4.4 market data, as it arrives on the wire, is readable by a
/// **stock FIX 4.4 decoder**: every message here is decoded with the decoders Artio generates
/// from the FIX 4.4 dictionary, with validation on, and the book is rebuilt from the standard
/// fields alone.
///
/// The one element outside FIX 4.4 is `RptSeq (83)` at message level on `35=W` and on book
/// `35=X` (the documented extension that carries the per-instrument sequence). The stock decoder
/// accepts it and reads everything else unchanged.
class MarketDataStockDecoderSystemTest extends IncrementalTopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final int AAPL_ID = 1;
    private static final int MD_ENTRY_ID = 278;
    private static final int TRADING_HALT = 2;

    @Autowired
    private TradingScheduler scheduler;

    /// `35=W`: the snapshot names its instrument once, lists only book levels, and validates.
    /// `35=X`: every entry carries its action, its type and its instrument, and validates.
    @Test
    @DisplayName("snapshot and book update decode with a stock fix 44 decoder")
    void snapshotAndBookUpdateDecodeWithAStockFix44Decoder() {
        String resting = id();
        artioOrderEntryClient.send(limitOrder(resting, "MSFT", '1', "40", "100"));
        artioOrderEntryClient.awaitExecReport(resting, TIMEOUT);

        artioMarketDataClient.subscribeIncremental("MSFT");
        FixView snapshotView = artioMarketDataClient.awaitSnapshot("MSFT", TIMEOUT);

        MarketDataSnapshotFullRefreshDecoder snapshot = new MarketDataSnapshotFullRefreshDecoder();
        decode(snapshot::decode, snapshotView);
        assertThat(snapshot.validate()).as("35=W: invalid tag %d, reason %d", snapshot.invalidTagId(),
                snapshot.rejectReason()).isTrue();
        assertThat(snapshot.symbolAsString()).isEqualTo("MSFT");
        assertThat(snapshot.noMDEntriesGroupCounter()).isEqualTo(1);
        for (final MarketDataSnapshotFullRefreshDecoder.MDEntriesGroupDecoder level
                : snapshot.mDEntriesGroupIterator()) {
            assertThat(level.mDEntryType()).as("a book level, never a status row").isEqualTo('0');
            assertThat(new BigDecimal(level.mDEntryPx().toString())).isEqualByComparingTo("100");
            assertThat(new BigDecimal(level.mDEntrySize().toString())).isEqualByComparingTo("40");
        }
        assertThat(snapshotView.isSetField(FixTags.RPT_SEQ)).as("RptSeq (83), the documented extension").isTrue();

        String second = id();
        artioOrderEntryClient.send(limitOrder(second, "MSFT", '1', "60", "99"));
        artioOrderEntryClient.awaitExecReport(second, TIMEOUT);
        FixView updateView = artioMarketDataClient.awaitIncremental("MSFT", TIMEOUT);

        MarketDataIncrementalRefreshDecoder update = new MarketDataIncrementalRefreshDecoder();
        decode(update::decode, updateView);
        assertThat(update.validate()).as("35=X: invalid tag %d, reason %d", update.invalidTagId(),
                update.rejectReason()).isTrue();
        assertThat(update.noMDEntriesGroupCounter()).isEqualTo(1);
        for (final MarketDataIncrementalRefreshDecoder.MDEntriesGroupDecoder entry : update.mDEntriesGroupIterator()) {
            assertThat(entry.mDUpdateAction()).as("MDUpdateAction (279) = New").isEqualTo('0');
            assertThat(entry.mDEntryType()).isEqualTo('0');
            assertThat(entry.symbolAsString()).as("Symbol (55) inside the entry").isEqualTo("MSFT");
            assertThat(new BigDecimal(entry.mDEntryPx().toString())).isEqualByComparingTo("99");
            assertThat(new BigDecimal(entry.mDEntrySize().toString())).isEqualByComparingTo("60");
        }
        assertThat(updateView.getInt(FixTags.RPT_SEQ)).isGreaterThan(snapshotView.getInt(FixTags.RPT_SEQ));
    }

    /// A trade print is one `35=X` entry: `MDUpdateAction=New`, `MDEntryType=Trade`, the trade id
    /// in `MDEntryID (278)`, and no `RptSeq` (a print is not a step in the book's sequence).
    @Test
    @DisplayName("trade print decodes with a stock fix 44 decoder with its id in md entry id")
    void tradePrintDecodesWithAStockFix44DecoderWithItsIdInMdEntryId() {
        artioMarketDataClient.requestTrades(true);
        artioMarketDataClient.subscribeIncremental("MSFT");
        artioMarketDataClient.awaitSnapshot("MSFT", TIMEOUT);

        String buy = id();
        artioOrderEntryClient.send(limitOrder(buy, "MSFT", '1', "25", "101"));
        artioOrderEntryClient.awaitExecReport(buy, TIMEOUT);
        String sell = id();
        artioOrderEntryClient.send(limitOrder(sell, "MSFT", '2', "25", "101"));
        artioOrderEntryClient.awaitExecReport(sell, TIMEOUT);

        FixView printView = awaitTradePrint("MSFT");
        assertThat(printView.isSetField(FixTags.RPT_SEQ)).as("no RptSeq (83) on a trade print").isFalse();

        MarketDataIncrementalRefreshDecoder print = new MarketDataIncrementalRefreshDecoder();
        decode(print::decode, printView);
        assertThat(print.validate()).as("trade print: invalid tag %d, reason %d", print.invalidTagId(),
                print.rejectReason()).isTrue();
        assertThat(print.noMDEntriesGroupCounter()).isEqualTo(1);
        for (final MarketDataIncrementalRefreshDecoder.MDEntriesGroupDecoder entry : print.mDEntriesGroupIterator()) {
            assertThat(entry.mDUpdateAction()).isEqualTo('0');
            assertThat(entry.mDEntryType()).isEqualTo('2');
            assertThat(Long.parseLong(entry.mDEntryIDAsString())).as("trade id in MDEntryID").isPositive();
            assertThat(entry.symbolAsString()).isEqualTo("MSFT");
            assertThat(new BigDecimal(entry.mDEntryPx().toString())).isEqualByComparingTo("101");
            assertThat(new BigDecimal(entry.mDEntrySize().toString())).isEqualByComparingTo("25");
        }
    }

    /// A subscriber that joins while the instrument is halted learns so: its first snapshot is
    /// followed by a `35=f` with the current status. A subscriber joining an instrument in
    /// continuous trading gets no such message.
    @Test
    @DisplayName("joiner of a halted instrument receives its status after the snapshot")
    void joinerOfAHaltedInstrumentReceivesItsStatusAfterTheSnapshot() {
        // A first subscription sees the halt broadcast, which proves the feed has applied it.
        artioMarketDataClient.subscribeIncremental("AAPL");
        artioMarketDataClient.awaitSnapshot("AAPL", TIMEOUT);
        scheduler.transition(AAPL_ID, TradingState.HALTED, AuctionSubPhase.NONE);
        FixView broadcast = artioMarketDataClient.awaitSecurityStatus("AAPL", TIMEOUT);
        assertThat(broadcast.getInt(FixTags.SECURITY_TRADING_STATUS)).isEqualTo(TRADING_HALT);

        // Join afresh: snapshot first, then the status.
        artioMarketDataClient.clearCaptured();
        artioMarketDataClient.subscribeIncremental("AAPL");
        artioMarketDataClient.awaitSnapshot("AAPL", TIMEOUT);
        FixView statusView = artioMarketDataClient.awaitSecurityStatus("AAPL", TIMEOUT);

        SecurityStatusDecoder status = new SecurityStatusDecoder();
        decode(status::decode, statusView);
        assertThat(status.validate()).as("35=f: invalid tag %d, reason %d", status.invalidTagId(),
                status.rejectReason()).isTrue();
        assertThat(status.symbolAsString()).isEqualTo("AAPL");
        assertThat(status.securityTradingStatus()).isEqualTo(TRADING_HALT);
        List<String> order = artioMarketDataClient.capturedMessages().stream()
                .map(FixView::msgType).filter(t -> "W".equals(t) || "f".equals(t)).toList();
        assertThat(order).as("the status follows the snapshot").startsWith("W", "f");

        // An instrument in continuous trading: the snapshot, and nothing else.
        artioMarketDataClient.subscribeIncremental("MSFT");
        artioMarketDataClient.awaitSnapshot("MSFT", TIMEOUT);
        assertThat(artioMarketDataClient.awaitVenueProcessed(TIMEOUT)).isTrue();
        assertThat(artioMarketDataClient.capturedMessages())
                .noneMatch(m -> "f".equals(m.msgType()) && "MSFT".equals(m.getString(FixTags.SYMBOL)));
    }

    // ----- helpers -----

    private FixView awaitTradePrint(final String symbol) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            FixView next = artioMarketDataClient.awaitIncremental(symbol, TIMEOUT);
            if (next.isSetField(MD_ENTRY_ID)) {
                return next;
            }
        }
        throw new AssertionError("No trade print (35=X with MDEntryID) for " + symbol + " within " + TIMEOUT);
    }

    private static void decode(final WireDecoder decoder, final FixView view) {
        byte[] bytes = ((ArtioFixView) view).bytes();
        decoder.decode(new MutableAsciiBuffer(bytes), 0, bytes.length);
    }

    @FunctionalInterface
    private interface WireDecoder {
        int decode(uk.co.real_logic.artio.util.AsciiBuffer buffer, int offset, int length);
    }

    private static String id() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static Encoder limitOrder(final String clOrdId, final String symbol,
                                       final char side, final String qty, final String price) {
        return ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol(symbol).side(side).orderType('2')
                .quantity(qty).price(price).build();
    }
}
