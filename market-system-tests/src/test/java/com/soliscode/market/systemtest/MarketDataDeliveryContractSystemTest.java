/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.app.config.TradingScheduler;
import com.soliscode.market.test.IncrementalTopologyASystemTest;
import com.soliscode.market.test.fix.ArtioFixView;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.marketdata.ArtioMarketDataTestClient;

import uk.co.real_logic.artio.builder.Encoder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0216 — the message types each kind of market-data subscriber receives, over the wire,
/// for a book change, a trade and a halt. Two sessions subscribe to the same instrument: one
/// for full refresh (`MDUpdateType=0`), one for incremental refresh (`MDUpdateType=1`).
///
/// - Book change: the full-refresh subscriber gets a `35=W` and never a `35=X`; the
///   incremental subscriber gets a `35=X` and no snapshot beyond its first.
/// - Trade: only a subscriber that listed `MDEntryType=2` hears of it: the incremental one as
///   a trade-print `35=X`, the full-refresh one as the last entry of its next `35=W`.
/// - Halt: both get the `35=f`, and both get the `35=W` of the frozen book.
class MarketDataDeliveryContractSystemTest extends IncrementalTopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final int AAPL_ID = 1;
    private static final int MD_ENTRY_ID = 278;
    private static final String TRADE_ENTRY = "\u0001269=2\u0001";

    @Autowired
    private TradingScheduler scheduler;

    private ArtioMarketDataTestClient fullRefresh;
    private ArtioMarketDataTestClient incremental;

    @BeforeEach
    void twoSubscribers() {
        fullRefresh = artioMarketDataClient;
        incremental = additionalArtioMarketDataClient("ARTIOMDT0216");
    }

    @Test
    @DisplayName("book change full refresh gets a snapshot incremental gets a delta")
    void bookChangeFullRefreshGetsASnapshotIncrementalGetsADelta() {
        fullRefresh.subscribe("AAPL");
        fullRefresh.awaitSnapshot("AAPL", TIMEOUT);
        incremental.subscribeIncremental("AAPL");
        incremental.awaitSnapshot("AAPL", TIMEOUT);

        String id = id();
        artioOrderEntryClient.send(limitOrder(id, "AAPL", '1', "30", "95"));
        artioOrderEntryClient.awaitExecReport(id, TIMEOUT);

        FixView delta = incremental.awaitIncremental("AAPL", TIMEOUT);
        FixView snapshot = fullRefresh.awaitSnapshot("AAPL", TIMEOUT);
        assertThat(snapshot.getInt(FixTags.RPT_SEQ)).as("the snapshot is of the book after the change")
                .isEqualTo(delta.getInt(FixTags.RPT_SEQ));

        // A trade neither subscriber asked to hear about: no trade print, no trade entry.
        String sell = id();
        artioOrderEntryClient.send(limitOrder(sell, "AAPL", '2', "30", "95"));
        artioOrderEntryClient.awaitExecReport(sell, TIMEOUT);
        incremental.awaitIncremental("AAPL", TIMEOUT);
        fullRefresh.awaitSnapshot("AAPL", TIMEOUT);

        assertThat(fullRefresh.awaitVenueProcessed(TIMEOUT)).isTrue();
        assertThat(incremental.awaitVenueProcessed(TIMEOUT)).isTrue();
        assertThat(types(fullRefresh)).as("a full-refresh subscriber never receives a 35=X")
                .doesNotContain("X").contains("W");
        assertThat(types(incremental).stream().filter("W"::equals).count())
                .as("an incremental subscriber that keeps up gets no snapshot after its first").isEqualTo(1);
        assertThat(incremental.capturedMessages()).as("no trade print without MDEntryType=2 in the request")
                .noneMatch(m -> m.isSetField(MD_ENTRY_ID));
        assertThat(fullRefresh.capturedMessages()).noneMatch(MarketDataDeliveryContractSystemTest::hasTradeEntry);
    }

    @Test
    @DisplayName("trade reaches only subscribers that asked for trades each in its own form")
    void tradeReachesOnlySubscribersThatAskedForTradesEachInItsOwnForm() {
        fullRefresh.requestTrades(true);
        fullRefresh.subscribe("AAPL");
        fullRefresh.awaitSnapshot("AAPL", TIMEOUT);
        incremental.requestTrades(true);
        incremental.subscribeIncremental("AAPL");
        incremental.awaitSnapshot("AAPL", TIMEOUT);

        String buy = id();
        artioOrderEntryClient.send(limitOrder(buy, "AAPL", '1', "25", "101"));
        artioOrderEntryClient.awaitExecReport(buy, TIMEOUT);
        String sell = id();
        artioOrderEntryClient.send(limitOrder(sell, "AAPL", '2', "25", "101"));
        artioOrderEntryClient.awaitExecReport(sell, TIMEOUT);

        // Incremental: a trade-print 35=X.
        FixView print = null;
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (print == null && System.nanoTime() < deadline) {
            FixView next = incremental.awaitIncremental("AAPL", TIMEOUT);
            if (next.isSetField(MD_ENTRY_ID)) {
                print = next;
            }
        }
        assertThat(print).as("trade print for the incremental subscriber").isNotNull();

        // Full refresh: the trade is the last entry of a snapshot, and no 35=X ever arrives.
        FixView withTrade = null;
        while (withTrade == null && System.nanoTime() < deadline) {
            FixView next = fullRefresh.awaitSnapshot("AAPL", TIMEOUT);
            if (hasTradeEntry(next)) {
                withTrade = next;
            }
        }
        assertThat(withTrade).as("snapshot carrying the last trade").isNotNull();
        assertThat(fullRefresh.awaitVenueProcessed(TIMEOUT)).isTrue();
        assertThat(types(fullRefresh)).doesNotContain("X");
    }

    /// T-0234: a trade made by an auction uncross is published like any other trade. (An uncross
    /// used to change the book without any trade reaching market data.)
    @Test
    @DisplayName("auction trade reaches subscribers that asked for trades")
    void auctionTradeReachesSubscribersThatAskedForTrades() {
        fullRefresh.requestTrades(true);
        fullRefresh.subscribe("AAPL");
        fullRefresh.awaitSnapshot("AAPL", TIMEOUT);
        incremental.requestTrades(true);
        incremental.subscribeIncremental("AAPL");
        incremental.awaitSnapshot("AAPL", TIMEOUT);

        scheduler.transition(AAPL_ID, TradingState.INTRADAY_AUCTION, AuctionSubPhase.COLLECTING);
        String buy = id();
        artioOrderEntryClient.send(limitOrder(buy, "AAPL", '1', "25", "103"));
        artioOrderEntryClient.awaitExecReport(buy, TIMEOUT);
        String sell = id();
        artioOrderEntryClient.send(limitOrder(sell, "AAPL", '2', "25", "99"));
        artioOrderEntryClient.awaitExecReport(sell, TIMEOUT);
        assertThat(incremental.awaitVenueProcessed(TIMEOUT)).isTrue();
        assertThat(incremental.capturedMessages()).as("no trade while the call collects orders")
                .noneMatch(m -> m.isSetField(MD_ENTRY_ID));

        scheduler.transition(AAPL_ID, TradingState.INTRADAY_AUCTION, AuctionSubPhase.UNCROSSING);
        artioOrderEntryClient.awaitExecReportWithType(buy, 'F', TIMEOUT);

        FixView print = null;
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (print == null && System.nanoTime() < deadline) {
            FixView next = incremental.awaitIncremental("AAPL", TIMEOUT);
            if (next.isSetField(MD_ENTRY_ID)) {
                print = next;
            }
        }
        assertThat(print).as("trade print of the auction trade for the incremental subscriber").isNotNull();
        FixView withTrade = null;
        while (withTrade == null && System.nanoTime() < deadline) {
            FixView next = fullRefresh.awaitSnapshot("AAPL", TIMEOUT);
            if (hasTradeEntry(next)) {
                withTrade = next;
            }
        }
        assertThat(withTrade).as("snapshot carrying the auction trade").isNotNull();
    }

    @Test
    @DisplayName("halt both subscribers get the status and the frozen book")
    void haltBothSubscribersGetTheStatusAndTheFrozenBook() {
        fullRefresh.subscribe("AAPL");
        fullRefresh.awaitSnapshot("AAPL", TIMEOUT);
        incremental.subscribeIncremental("AAPL");
        incremental.awaitSnapshot("AAPL", TIMEOUT);

        String id = id();
        artioOrderEntryClient.send(limitOrder(id, "AAPL", '1', "30", "94"));
        artioOrderEntryClient.awaitExecReport(id, TIMEOUT);
        incremental.awaitIncremental("AAPL", TIMEOUT);
        fullRefresh.awaitSnapshot("AAPL", TIMEOUT);

        scheduler.transition(AAPL_ID, TradingState.HALTED, AuctionSubPhase.NONE);

        assertThat(fullRefresh.awaitSecurityStatus("AAPL", TIMEOUT).getInt(FixTags.SECURITY_TRADING_STATUS))
                .isEqualTo(2);
        assertThat(incremental.awaitSecurityStatus("AAPL", TIMEOUT).getInt(FixTags.SECURITY_TRADING_STATUS))
                .isEqualTo(2);
        // The frozen book goes to both: for the incremental subscriber it is the new baseline.
        fullRefresh.awaitSnapshot("AAPL", TIMEOUT);
        incremental.awaitSnapshot("AAPL", TIMEOUT);
        assertThat(types(fullRefresh)).doesNotContain("X");
    }

    private static List<String> types(final ArtioMarketDataTestClient client) {
        return client.capturedMessages().stream().map(FixView::msgType).toList();
    }

    private static boolean hasTradeEntry(final FixView message) {
        return "W".equals(message.msgType())
                && new String(((ArtioFixView) message).bytes(), StandardCharsets.US_ASCII).contains(TRADE_ENTRY);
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
