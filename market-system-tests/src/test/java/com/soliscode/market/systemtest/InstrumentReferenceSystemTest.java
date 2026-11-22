/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;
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
import com.soliscode.market.session.ArtioMarketAcceptor;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.session.artiogen.builder.NewOrderSingleEncoder;
import com.soliscode.market.session.artiogen.builder.SecurityDefinitionRequestEncoder;
import com.soliscode.market.session.artiogen.builder.SecurityListRequestEncoder;
import com.soliscode.market.test.ArtioVenueSessions;
import com.soliscode.market.test.PooledArtioClientSupport;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.ArtioFixView;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.marketdata.ArtioMarketDataTestClient;

import io.aeron.driver.MediaDriver;

import static org.assertj.core.api.Assertions.assertThat;

/// Feature 041 (T-0294) over the FIX wire: a U.S. Treasury note defined in the settings by its
/// CUSIP (`topology-a-treasury`) is discovered through SecurityList and SecurityDefinition with its
/// 1/256 tick on order entry and market data, traded by SecurityID, subscribed to by SecurityID, and
/// reported with its reference data on the ExecutionReport, the drop copy's TradeCaptureReport and
/// market data.
///
/// Boots its own Topology A venue.
@Tag("system")
class InstrumentReferenceSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final String VENUE = "MARKET";
    private static final String CUSIP = "91282CJL6";
    private static final int OE_INBOUND_STREAM_ID = 13;
    private static final int OE_OUTBOUND_STREAM_ID = 14;
    private static final int DC_INBOUND_STREAM_ID = 15;
    private static final int DC_OUTBOUND_STREAM_ID = 16;

    private static ConfigurableApplicationContext venue;
    private static ArtioFixTestClient buyer;
    private static ArtioFixTestClient seller;
    private static ArtioFixTestClient dropCopy;
    private static ArtioMarketDataTestClient marketData;

    @BeforeAll
    static void startVenueWithATreasury() throws Exception {
        int oePort = SharedPortAllocator.allocate();
        int mdPort = SharedPortAllocator.allocate();
        int dcPort = SharedPortAllocator.allocate();
        venue = new SpringApplicationBuilder(MarketApplication.class)
                .bannerMode(Banner.Mode.OFF)
                .profiles("topology-a", "topology-a-treasury")
                .web(WebApplicationType.NONE)
                .run(
                        "--market.order-entry.port=" + oePort,
                        "--market.market-data.port=" + mdPort,
                        "--market.drop-copy.port=" + dcPort,
                        "--market.drop-copy.store-path=" + Files.createTempDirectory("treasury-dc-"),
                        "--market.transport.type=IN_PROCESS",
                        "--market.persistence.enabled=false",
                        "--market.metrics.enabled=false");
        venue.getBean(MarketStateManager.class).open();
        String aeronDirectory = venue.getBean(MediaDriver.class).aeronDirectoryName();
        buyer = client(oePort, "ARTIOCLIENT1", OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID, aeronDirectory);
        ArtioVenueSessions.awaitAcquired(venue, VENUE, "ARTIOCLIENT1", TIMEOUT);
        seller = client(oePort, "ARTIOCLIENT2", OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID, aeronDirectory);
        ArtioVenueSessions.awaitAcquired(venue, VENUE, "ARTIOCLIENT2", TIMEOUT);
        dropCopy = client(dcPort, "ARTIODCCLIENT1", DC_INBOUND_STREAM_ID, DC_OUTBOUND_STREAM_ID, aeronDirectory);
        awaitRegistered("ARTIODCCLIENT1");
        marketData = PooledArtioClientSupport.startMdClient("localhost", mdPort, "TREASMD", VENUE, aeronDirectory,
                venue);
    }

    @AfterAll
    static void stopVenue() {
        if (marketData != null) {
            marketData.stop();
        }
        for (final ArtioFixTestClient client : new ArtioFixTestClient[] {buyer, seller, dropCopy}) {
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
    @DisplayName("the security list has every instrument and the treasurys cusip and tick")
    void theSecurityListHasEveryInstrumentAndTheTreasurysCusipAndTick() {
        SecurityListRequestEncoder request = new SecurityListRequestEncoder();
        request.securityReqID("LIST-" + uniqueId());
        request.securityListRequestType(4);
        buyer.send(request);

        String list = raw(buyer.awaitMessage("y", TIMEOUT));
        assertThat(list).contains("|560=0|").contains("|146=3|").contains("|55=AAPL|").contains("|55=MSFT|");
        assertThat(list).contains("|55=UST10Y|48=" + CUSIP + "|22=1|167=TNOTE|").contains("|969=0.00390625|")
                .contains("|223=4.5|").contains("|541=20331115|").contains("|15=USD|");
    }

    @Test
    @DisplayName("the security definition by cusip describes the treasury and an unknown one cannot match")
    void theSecurityDefinitionByCusipDescribesTheTreasuryAndAnUnknownOneCannotMatch() {
        buyer.clearCaptured();
        SecurityDefinitionRequestEncoder request = new SecurityDefinitionRequestEncoder();
        request.securityReqID("DEF-" + uniqueId());
        request.securityRequestType(0);
        request.instrument().securityID(CUSIP);
        request.instrument().securityIDSource("1");
        buyer.send(request);
        String definition = raw(buyer.awaitMessage("d", TIMEOUT));
        assertThat(definition).contains("|323=1|").contains("|55=UST10Y|48=" + CUSIP + "|")
                .contains("|969=0.00390625|");

        buyer.clearCaptured();
        request.securityReqID("DEF-" + uniqueId());
        request.instrument().securityID("912810TM0");
        buyer.send(request);
        assertThat(raw(buyer.awaitMessage("d", TIMEOUT))).contains("|323=6|");
    }

    @Test
    @DisplayName("an order by security id trades and its reports carry the reference data")
    void anOrderBySecurityIdTradesAndItsReportsCarryTheReferenceData() {
        String sell = uniqueId();
        seller.send(order(sell, null, CUSIP, '2', "99.515625"), sell);
        FixView sellAck = seller.awaitExecReport(sell, TIMEOUT);
        assertThat(sellAck.getString(FixTags.ORD_STATUS)).as(raw(sellAck)).isEqualTo("0");
        assertThat(raw(sellAck)).contains("|55=UST10Y|48=" + CUSIP + "|22=1|167=TNOTE|541=20331115|");

        String buy = uniqueId();
        buyer.send(order(buy, "UST10Y", null, '1', "99.515625"), buy);
        FixView fill = awaitFill(buyer, buy);
        assertThat(fill.getString(FixTags.LAST_PX)).isEqualTo("99.515625");
        assertThat(raw(fill)).contains("|48=" + CUSIP + "|22=1|");

        FixView tcr = dropCopy.awaitMessage("AE", TIMEOUT);
        assertThat(raw(tcr)).contains("|55=UST10Y|48=" + CUSIP + "|22=1|");
    }

    @Test
    @DisplayName("a market data subscription by cusip is answered and the snapshot carries the reference data")
    void aMarketDataSubscriptionByCusipIsAnsweredAndTheSnapshotCarriesTheReferenceData() {
        marketData.subscribeBySecurityId("UST10Y", CUSIP, "1");
        FixView snapshot = marketData.awaitSnapshot("UST10Y", TIMEOUT);
        assertThat(raw(snapshot)).contains("|55=UST10Y|48=" + CUSIP + "|22=1|");
    }

    @Test
    @DisplayName("the security list is answered on the market data port too")
    void theSecurityListIsAnsweredOnTheMarketDataPortToo() {
        SecurityListRequestEncoder request = new SecurityListRequestEncoder();
        request.securityReqID("MDLIST-" + uniqueId());
        request.securityListRequestType(4);
        marketData.send(request);
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        String list = null;
        while (list == null && System.nanoTime() < deadline) {
            for (final FixView m : marketData.capturedMessages()) {
                if ("y".equals(m.msgType())) {
                    list = raw(m);
                }
            }
            LockSupport.parkNanos(Duration.ofMillis(50).toNanos());
        }
        assertThat(list).as("a SecurityList on the market-data port").isNotNull()
                .contains("|55=UST10Y|48=" + CUSIP + "|").contains("|969=0.00390625|");
    }

    @Test
    @DisplayName("an order by an unknown or mismatched security id is rejected with the reason")
    void anOrderByAnUnknownOrMismatchedSecurityIdIsRejectedWithTheReason() {
        String unknown = uniqueId();
        buyer.send(order(unknown, null, "912810TM0", '1', "99.5"), unknown);
        FixView rejected = buyer.awaitExecReport(unknown, TIMEOUT);
        assertThat(rejected.getString(FixTags.ORD_STATUS)).isEqualTo("8");
        assertThat(rejected.getString(FixTags.TEXT)).isEqualTo("Unknown SecurityID 912810TM0 (SecurityIDSource 1)");

        String mismatched = uniqueId();
        buyer.send(order(mismatched, "AAPL", CUSIP, '1', "99.5"), mismatched);
        FixView refused = buyer.awaitExecReport(mismatched, TIMEOUT);
        assertThat(refused.getString(FixTags.TEXT)).isEqualTo("SecurityID " + CUSIP + " (SecurityIDSource 1) is not"
                + " Symbol AAPL");
    }

    private static NewOrderSingleEncoder order(final String clOrdId, final @Nullable String symbol,
            final @Nullable String securityId, final char side, final String price) {
        NewOrderSingleEncoder enc = new NewOrderSingleEncoder();
        enc.clOrdID(clOrdId);
        enc.handlInst('1');
        if (symbol != null) {
            enc.instrument().symbol(symbol);
        }
        if (securityId != null) {
            enc.instrument().securityID(securityId);
            enc.instrument().securityIDSource("1");
        }
        enc.side(side);
        enc.ordType('2');
        enc.orderQtyData().orderQty(1_000_000, 0);
        BigDecimal px = new BigDecimal(price);
        enc.price(px.unscaledValue().longValueExact(), px.scale());
        enc.transactTime("20260105-12:00:00.000".getBytes(StandardCharsets.US_ASCII));
        return enc;
    }

    private static FixView awaitFill(final ArtioFixTestClient client, final String clOrdId) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            for (final FixView m : client.capturedMessages()) {
                if ("8".equals(m.msgType()) && m.isSetField(FixTags.CL_ORD_ID)
                        && clOrdId.equals(m.getString(FixTags.CL_ORD_ID)) && m.getChar(FixTags.EXEC_TYPE) == 'F') {
                    return m;
                }
            }
            LockSupport.parkNanos(Duration.ofMillis(50).toNanos());
        }
        throw new AssertionError("no fill for " + clOrdId);
    }

    private static String raw(final FixView view) {
        return view instanceof ArtioFixView artio
                ? new String(artio.bytes(), StandardCharsets.US_ASCII).replace('\u0001', '|') : view.toString();
    }

    private static ArtioFixTestClient client(final int port, final String compId, final int inbound,
            final int outbound, final String aeronDirectory) {
        ArtioFixTestClient client = new ArtioFixTestClient("localhost", port, compId, VENUE,
                ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS, aeronDirectory);
        client.libraryStreamIds(inbound, outbound);
        client.start();
        return client;
    }

    private static void awaitRegistered(final String compId) {
        ArtioMarketAcceptor acceptor = venue.getBean(ArtioMarketAcceptor.class);
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (!acceptor.isSessionRegistered(VENUE, compId) && System.nanoTime() < deadline) {
            LockSupport.parkNanos(Duration.ofMillis(5).toNanos());
        }
    }

    private static String uniqueId() {
        return UUID.randomUUID().toString().substring(0, 12);
    }
}
