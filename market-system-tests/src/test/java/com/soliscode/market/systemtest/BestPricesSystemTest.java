/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.session.BestPriceCache;
import com.soliscode.market.session.CinbBestPriceMonitor;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.test.ArtioVenueSessions;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import io.aeron.driver.MediaDriver;
import uk.co.real_logic.artio.builder.Encoder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0323: the session layer's best bid and ask follow the book, and every check that reads them
/// works on a book that has prices and no trade yet (`topology-a-best-prices`, one instrument per
/// check). Before T-0323 nothing fed them: a market order was refused for want of a reference, the
/// band against the opposite side was skipped, a midpoint peg was refused, and PDI and CINB saw no
/// best.
@Tag("system")
class BestPricesSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final String VENUE = "MARKET";
    private static final int OE_INBOUND_STREAM_ID = 13;
    private static final int OE_OUTBOUND_STREAM_ID = 14;

    private static ConfigurableApplicationContext venue;
    private static ArtioFixTestClient buyer;
    private static ArtioFixTestClient seller;

    @BeforeAll
    static void startTheVenue() throws Exception {
        int oePort = SharedPortAllocator.allocate();
        venue = new SpringApplicationBuilder(MarketApplication.class)
                .bannerMode(Banner.Mode.OFF)
                .profiles("topology-a", "topology-a-best-prices")
                .web(WebApplicationType.NONE)
                .run(
                        "--market.order-entry.port=" + oePort,
                        "--market.market-data.port=" + SharedPortAllocator.allocate(),
                        "--market.drop-copy.port=" + SharedPortAllocator.allocate(),
                        "--market.drop-copy.store-path=" + Files.createTempDirectory("best-prices-dc-"),
                        "--market.transport.type=IN_PROCESS",
                        "--market.persistence.enabled=false",
                        "--market.metrics.enabled=false");
        venue.getBean(MarketStateManager.class).open();
        String aeronDirectory = venue.getBean(MediaDriver.class).aeronDirectoryName();
        buyer = client(oePort, "ARTIOCLIENT1", aeronDirectory);
        ArtioVenueSessions.awaitAcquired(venue, VENUE, "ARTIOCLIENT1", TIMEOUT);
        seller = client(oePort, "ARTIOCLIENT2", aeronDirectory);
        ArtioVenueSessions.awaitAcquired(venue, VENUE, "ARTIOCLIENT2", TIMEOUT);
    }

    @AfterAll
    static void stopTheVenue() {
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

    @Test
    @DisplayName("a market order before the first trade is counted at the best offer and trades")
    void aMarketOrderBeforeTheFirstTradeIsCountedAtTheBestOfferAndTrades() {
        rest(seller, "BPMKT", '2', "10", "100");
        awaitBestAsk(11, "100");

        String market = id();
        buyer.send(ArtioNewOrderSingleBuilder.create().clOrdId(market).symbol("BPMKT").side('1').orderType('1')
                .quantity("10").build(), market);

        FixView fill = buyer.awaitExecReportWithType(market, 'F', TIMEOUT);
        assertThat(fill.getString(FixTags.LAST_PX)).isEqualTo("100");
    }

    @Test
    @DisplayName("the price band is measured from the best opposite")
    void thePriceBandIsMeasuredFromTheBestOpposite() {
        rest(seller, "BPBAND", '2', "10", "100");
        awaitBestAsk(12, "100");

        String outside = id();
        buyer.send(limit(outside, "BPBAND", '1', "1", "110"), outside);
        FixView refused = buyer.awaitExecReport(outside, TIMEOUT);
        assertThat(refused.getString(FixTags.ORD_STATUS)).as("110 is 10% over the best offer").isEqualTo("8");

        String inside = id();
        buyer.send(limit(inside, "BPBAND", '1', "1", "104"), inside);
        assertThat(buyer.awaitExecReportWithType(inside, 'F', TIMEOUT).getString(FixTags.LAST_PX))
                .as("104 is within 5%").isEqualTo("100");
    }

    @Test
    @DisplayName("a midpoint peg is accepted once both sides have prices")
    void aMidpointPegIsAcceptedOnceBothSidesHavePrices() {
        String early = id();
        buyer.send(peg(early, "BPPEG", '1', "99"), early);
        assertThat(buyer.awaitExecReport(early, TIMEOUT).getString(FixTags.ORD_STATUS))
                .as("no reference on an empty book").isEqualTo("8");

        rest(buyer, "BPPEG", '1', "10", "98");
        rest(seller, "BPPEG", '2', "10", "102");
        awaitBestAsk(13, "102");

        String peg = id();
        buyer.send(peg(peg, "BPPEG", '1', "99"), peg);
        assertThat(buyer.awaitExecReport(peg, TIMEOUT).getString(FixTags.ORD_STATUS)).isEqualTo("0");
    }

    @Test
    @DisplayName("a pdi order that would take the best offer is refused")
    void aPdiOrderThatWouldTakeTheBestOfferIsRefused() {
        rest(seller, "BPPDI", '2', "10", "100");
        awaitBestAsk(14, "100");

        String pdi = id();
        buyer.send(ArtioNewOrderSingleBuilder.create().clOrdId(pdi).symbol("BPPDI").side('1').orderType('2')
                .quantity("1").price("100").execInst("6").build(), pdi);
        FixView refused = buyer.awaitExecReport(pdi, TIMEOUT);
        assertThat(refused.getString(FixTags.ORD_STATUS)).isEqualTo("8");
        assertThat(refused.getString(FixTags.TEXT)).contains("PDI buy would aggress");
    }

    @Test
    @DisplayName("a cinb order is cancelled when a better bid arrives")
    void aCinbOrderIsCancelledWhenABetterBidArrives() {
        String cinb = id();
        buyer.send(ArtioNewOrderSingleBuilder.create().clOrdId(cinb).symbol("BPCINB").side('1').orderType('2')
                .quantity("10").price("100").execInst("d").build(), cinb);
        assertThat(buyer.awaitExecReport(cinb, TIMEOUT).getString(FixTags.ORD_STATUS)).isEqualTo("0");

        rest(seller, "BPCINB", '1', "10", "101");

        FixView cancelled = buyer.awaitExecReportWithType(cinb, '4', TIMEOUT);
        assertThat(cancelled.getString(FixTags.TEXT)).isEqualTo(CinbBestPriceMonitor.CANCEL_REASON_TEXT);
    }

    private static void rest(final ArtioFixTestClient client, final String symbol, final char side,
            final String qty, final String price) {
        String clOrdId = id();
        client.send(limit(clOrdId, symbol, side, qty, price), clOrdId);
        assertThat(client.awaitExecReport(clOrdId, TIMEOUT).getString(FixTags.ORD_STATUS))
                .as("%s %s %s@%s rests", symbol, side, qty, price).isEqualTo("0");
    }

    /// Waits until the session layer's cache holds the best offer, so a check that reads it is not
    /// racing the event that sets it.
    private static void awaitBestAsk(final int instrumentId, final String price) {
        BestPriceCache cache = venue.getBean(BestPriceCache.class);
        long expected = new BigDecimal(price).movePointRight(9).longValueExact();
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (cache.getBestAsk(instrumentId) != expected) {
            assertThat(System.nanoTime()).as("best ask of %d reaches %s (it is %d)", instrumentId, price,
                    cache.getBestAsk(instrumentId)).isLessThan(deadline);
            LockSupport.parkNanos(5_000_000L);
        }
    }

    private static Encoder limit(final String clOrdId, final String symbol,
            final char side, final String qty, final String price) {
        return ArtioNewOrderSingleBuilder.create().clOrdId(clOrdId).symbol(symbol).side(side).orderType('2')
                .quantity(qty).price(price).build();
    }

    private static Encoder peg(final String clOrdId, final String symbol,
            final char side, final String price) {
        return ArtioNewOrderSingleBuilder.create().clOrdId(clOrdId).symbol(symbol).side(side).orderType('2')
                .quantity("5").price(price).pegPriceType(2).build();
    }

    private static ArtioFixTestClient client(final int port, final String compId, final String aeronDirectory) {
        ArtioFixTestClient client = new ArtioFixTestClient("localhost", port, compId, VENUE,
                ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS, aeronDirectory);
        client.libraryStreamIds(OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID);
        client.start();
        return client;
    }

    private static String id() {
        return UUID.randomUUID().toString().substring(0, 12);
    }
}
