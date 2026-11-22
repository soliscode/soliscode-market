/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.nio.file.Files;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.FieldOverride;
import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.InstrumentUpdate;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.app.config.TradingScheduler;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.test.ArtioVenueSessions;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.marketdata.SbeFeedTestClient;

import io.aeron.driver.MediaDriver;
import uk.co.real_logic.artio.builder.Encoder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0232 — the SBE market-data feed (F-037) over the wire: its FIX control plane and its SBE
/// data channel, on a venue started with `market.md-sbe.enabled=true`.
///
/// This is the first test to run the feed in a started venue. It boots its own Topology A
/// venue (the shared one runs without the feed) with the feed's live channel on Aeron IPC, and
/// talks to it with [SbeFeedTestClient].
@Tag("system")
class SbeFeedSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final Duration FIRST_REQUEST_TIMEOUT = Duration.ofSeconds(5);
    private static final String VENUE = "MARKET";
    private static final String LIVE_CHANNEL = "aeron:ipc";
    private static final int LIVE_STREAM_ID = 5001;
    private static final int OE_INBOUND_STREAM_ID = 13;
    private static final int OE_OUTBOUND_STREAM_ID = 14;
    private static final int AAPL = 1;
    private static final int MSFT = 2;
    private static final Principal ADMIN =
            new Principal("rest-admin", Set.of("VENUE_OPERATOR"), "test:price-scale");

    private static ConfigurableApplicationContext venue;
    private static ArtioFixTestClient buyer;
    private static ArtioFixTestClient seller;
    private static SbeFeedTestClient feed;
    private static SbeFeedTestClient.Reply subscribed;

    @BeforeAll
    static void startVenueWithTheSbeFeed() throws Exception {
        int oePort = SharedPortAllocator.allocate();
        int controlPort = SharedPortAllocator.allocate();
        venue = new SpringApplicationBuilder(MarketApplication.class)
                .bannerMode(Banner.Mode.OFF)
                .profiles("topology-a")
                .web(WebApplicationType.NONE)
                .run(
                        "--market.order-entry.port=" + oePort,
                        "--market.market-data.port=" + SharedPortAllocator.allocate(),
                        "--market.drop-copy.port=" + SharedPortAllocator.allocate(),
                        "--market.drop-copy.store-path=" + Files.createTempDirectory("sbe-feed-dc-"),
                        "--market.transport.type=IN_PROCESS",
                        "--market.persistence.enabled=false",
                        "--market.metrics.enabled=false",
                        "--market.md-sbe.enabled=true",
                        "--market.md-sbe.control-plane.fix.port=" + controlPort,
                        "--market.md-sbe.default-plugin.channels.live-a=" + LIVE_CHANNEL,
                        "--market.md-sbe.default-plugin.channels.live-a-stream-id=" + LIVE_STREAM_ID);
        venue.getBean(MarketStateManager.class).open();
        String aeronDirectory = venue.getBean(MediaDriver.class).aeronDirectoryName();
        buyer = orderEntryClient(oePort, "ARTIOCLIENT1", aeronDirectory);
        seller = orderEntryClient(oePort, "ARTIOCLIENT2", aeronDirectory);
        feed = new SbeFeedTestClient("localhost", controlPort, "ARTIOCLIENT3", VENUE, aeronDirectory);
        feed.start();
        // The client is told nothing about the data channel: it subscribes, and joins the
        // channel the venue's accept reply names.
        // The venue drops a request that arrives between its logon reply and its library's
        // acquisition of the session (the T-0123 window, here on the control-plane session:
        // #243). The venue does not show when it has acquired a control-plane session, so one
        // resend is allowed. This class tests the feed, not that window.
        try {
            subscribed = feed.awaitReplies(feed.request('1', "AAPL"), 1, FIRST_REQUEST_TIMEOUT).get(0);
        } catch (final RuntimeException | AssertionError lost) {
            subscribed = feed.awaitReplies(feed.request('1', "AAPL"), 1, TIMEOUT).get(0);
        }
        feed.listen(subscribed);
    }

    @AfterAll
    static void stopVenue() {
        if (feed != null) {
            feed.close();
        }
        for (final ArtioFixTestClient client : new ArtioFixTestClient[] {buyer, seller}) {
            if (client != null) {
                client.stop();
            }
        }
        if (venue != null) {
            venue.close();
            venue = null;
        }
    }

    /// T-0232: the accept reply tells a subscriber where to listen: the transport kind and the
    /// live channel's Aeron URI and stream id. (It used to carry only a transport kind, and that
    /// said multicast whatever the channel was.) The trade tests below receive the feed on the
    /// channel this reply names.
    @Test
    @DisplayName("the accept reply names the live channel a subscriber listens on")
    void theAcceptReplyNamesTheLiveChannelASubscriberListensOn() {
        assertThat(subscribed.isReject()).isFalse();
        assertThat(subscribed.fields()).containsEntry(10000, "AERON_IPC")
                .containsEntry(10001, LIVE_CHANNEL + ";stream=" + LIVE_STREAM_ID)
                .as("no B feed and no snapshot channel are configured").doesNotContainKeys(10002, 10003);
        assertThat(feed.isLiveChannelConnected()).isTrue();
    }

    /// T-0232: one control-plane request naming two symbols is answered for both, each with its
    /// own accept reply naming its symbol. (Only the last symbol used to be served.)
    @Test
    @DisplayName("a control plane request naming two symbols is answered for both")
    void aControlPlaneRequestNamingTwoSymbolsIsAnsweredForBoth() {
        String mdReqId = feed.request('1', "AAPL", "MSFT");

        List<SbeFeedTestClient.Reply> replies = feed.awaitReplies(mdReqId, 2, TIMEOUT);

        assertThat(replies).hasSize(2).noneMatch(SbeFeedTestClient.Reply::isReject);
        assertThat(replies.stream().map(r -> r.fields().get(55)).toList()).containsExactly("AAPL", "MSFT");
        assertThat(replies).allSatisfy(r -> assertThat(r.fields()).as("transport kind (10000)").containsKey(10000));
    }

    /// T-0232: a request is all or nothing. One unknown symbol rejects it whole, once.
    @Test
    @DisplayName("a control plane request with an unknown symbol is rejected whole")
    void aControlPlaneRequestWithAnUnknownSymbolIsRejectedWhole() {
        String mdReqId = feed.request('1', "AAPL", "ZZZZ");

        List<SbeFeedTestClient.Reply> replies = feed.awaitReplies(mdReqId, 1, TIMEOUT);

        assertThat(replies.get(0).isReject()).isTrue();
        assertThat(replies.get(0).fields()).containsEntry(281, "0");
        assertThat(replies.get(0).fields().get(58)).contains("ZZZZ");
        String probe = feed.request('2', "MSFT");
        feed.awaitReplies(probe, 1, TIMEOUT);
        assertThat(feed.repliesTo(mdReqId)).as("no accept followed the reject").hasSize(1);
    }

    /// A trade in continuous trading is published on the SBE feed with its trade id, price and
    /// quantity.
    @Test
    @DisplayName("a continuous trade is published on the sbe feed")
    void aContinuousTradeIsPublishedOnTheSbeFeed() {
        String buyId = id();
        String sellId = id();
        buyer.send(limit(buyId, "MSFT", '1', "7", "50"), buyId);
        buyer.awaitExecReport(buyId, TIMEOUT);
        seller.send(limit(sellId, "MSFT", '2', "7", "50"), sellId);
        FixView fill = seller.awaitExecReportWithType(sellId, 'F', TIMEOUT);
        long tradeId = Long.parseLong(fill.getString(FixTags.TRADE_REPORT_ID));

        SbeFeedTestClient.Trade trade = feed.awaitTrade(t -> t.tradeId() == tradeId, TIMEOUT);

        assertThat(trade.instrumentId()).isEqualTo(MSFT);
        assertThat(trade.price()).isEqualTo(50 * PriceScale.UNIT);
        assertThat(trade.quantity()).isEqualTo(7);
    }

    /// T-0290 (ADR 046): a price in 256ths is published exactly, at 9 decimals (schema version 2's
    /// `Price` composite). MSFT's tick is set to 1/256 for the test and put back after.
    @Test
    @DisplayName("a trade at a binary fraction is published exactly")
    void aTradeAtABinaryFractionIsPublishedExactly() throws Exception {
        long tick = PriceScale.parse("0.00390625");
        tick(MSFT, tick);
        try {
            String buyId = id();
            String sellId = id();
            buyer.send(limit(buyId, "MSFT", '1', "3", "99.50390625"), buyId);
            buyer.awaitExecReport(buyId, TIMEOUT);
            seller.send(limit(sellId, "MSFT", '2', "3", "99.50390625"), sellId);
            FixView fill = seller.awaitExecReportWithType(sellId, 'F', TIMEOUT);
            long tradeId = Long.parseLong(fill.getString(FixTags.TRADE_REPORT_ID));

            SbeFeedTestClient.Trade trade = feed.awaitTrade(t -> t.tradeId() == tradeId, TIMEOUT);

            assertThat(trade.price()).as("99.50390625 at 9 decimals").isEqualTo(99_503_906_250L);
        } finally {
            tick(MSFT, PriceScale.UNIT);
        }
    }

    private static void tick(final int instrumentId, final long tick) throws Exception {
        venue.getBean(InstrumentService.class).updateInstrument(instrumentId, new InstrumentUpdate(
                tick, null, null, null, null, null, null, null, null, null, null, null, null,
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep()), ADMIN, "binary tick test").get(5, TimeUnit.SECONDS);
    }

    /// T-0234 (wire test moved here): a trade made by an auction uncross is published on the SBE
    /// feed like any other, at the auction price.
    @Test
    @DisplayName("an auction trade is published on the sbe feed")
    void anAuctionTradeIsPublishedOnTheSbeFeed() {
        TradingScheduler scheduler = venue.getBean(TradingScheduler.class);
        scheduler.transition(AAPL, TradingState.INTRADAY_AUCTION, AuctionSubPhase.COLLECTING);
        String buyId = id();
        String sellId = id();
        buyer.send(limit(buyId, "AAPL", '1', "9", "104"), buyId);
        buyer.awaitExecReport(buyId, TIMEOUT);
        seller.send(limit(sellId, "AAPL", '2', "9", "104"), sellId);
        seller.awaitExecReport(sellId, TIMEOUT);

        scheduler.transition(AAPL, TradingState.INTRADAY_AUCTION, AuctionSubPhase.UNCROSSING);

        FixView fill = seller.awaitExecReportWithType(sellId, 'F', TIMEOUT);
        long tradeId = Long.parseLong(fill.getString(FixTags.TRADE_REPORT_ID));
        SbeFeedTestClient.Trade trade = feed.awaitTrade(t -> t.tradeId() == tradeId, TIMEOUT);
        assertThat(trade.instrumentId()).isEqualTo(AAPL);
        assertThat(trade.price()).isEqualTo(104 * PriceScale.UNIT);
        assertThat(trade.quantity()).isEqualTo(9);
    }

    private static ArtioFixTestClient orderEntryClient(final int port, final String compId,
            final String aeronDirectory) {
        ArtioFixTestClient client = new ArtioFixTestClient("localhost", port, compId, VENUE,
                ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS, aeronDirectory);
        client.libraryStreamIds(OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID);
        client.start();
        ArtioVenueSessions.awaitAcquired(venue, VENUE, compId, Duration.ofSeconds(10));
        return client;
    }

    private static String id() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static Encoder limit(final String clOrdId, final String symbol, final char side, final String qty,
            final String price) {
        return ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol(symbol).side(side).orderType('2')
                .quantity(qty).price(price).build();
    }
}
