/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.api.FieldOverride;
import com.soliscode.market.api.GroupUpdate;
import com.soliscode.market.api.InstrumentGroupService;
import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.InstrumentUpdate;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.RfqWindowType;
import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.session.ArtioMarketAcceptor;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.test.ArtioVenueSessions;
import com.soliscode.market.test.PooledArtioClientSupport;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.ArtioFixView;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioQuoteBuilder;
import com.soliscode.market.test.fix.builder.ArtioQuoteRequestBuilder;
import com.soliscode.market.test.fix.builder.ArtioQuoteResponseBuilder;
import com.soliscode.market.test.marketdata.ArtioMarketDataTestClient;

import io.aeron.driver.MediaDriver;
import uk.co.real_logic.artio.builder.Encoder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0290 (ADR 046): over the FIX wire, prices in 256ths of a point are exact end to end. The
/// venue holds 9 decimals; a Treasury tick of 1/256 is 0.00390625, and 99-16+ is 99.515625.
///
/// Orders at 99.515625 and 99.50390625 trade at those prices and are reported exactly on the
/// ExecutionReport (Price, LastPx, AvgPx), the drop copy's TradeCaptureReport, FIX market data
/// (MDEntryPx) and an RFQ execution. The SBE feed is checked in [SbeFeedSystemTest]. Ticks of
/// 1/256, 1/128 and 1/64 are set at runtime and enforced.
///
/// Boots its own Topology A venue, so that no order another test left resting trades ahead of
/// these. AAPL and MSFT (tick 1.00) are set to a tick of 1/256 through the instrument service for
/// each test, and MSFT's group gets a TIMER quote window for the RFQ; `@AfterEach` puts them back.
@Tag("system")
class BinaryTickPriceSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final Duration WINDOW = Duration.ofSeconds(12);
    private static final int AAPL = 1;
    private static final int MSFT = 2;
    private static final String GROUP = "MDGRP";
    private static final long TICK_256 = PriceScale.parse("0.00390625");
    private static final Principal ADMIN =
            new Principal("rest-admin", Set.of("VENUE_OPERATOR"), "test:price-scale");
    private static final String VENUE = "MARKET";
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
    static void startVenue() throws Exception {
        int oePort = SharedPortAllocator.allocate();
        int mdPort = SharedPortAllocator.allocate();
        int dcPort = SharedPortAllocator.allocate();
        venue = new SpringApplicationBuilder(MarketApplication.class)
                .bannerMode(Banner.Mode.OFF)
                .profiles("topology-a")
                .web(WebApplicationType.NONE)
                .run(
                        "--market.order-entry.port=" + oePort,
                        "--market.market-data.port=" + mdPort,
                        "--market.drop-copy.port=" + dcPort,
                        "--market.drop-copy.store-path=" + Files.createTempDirectory("binary-tick-dc-"),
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
        marketData = PooledArtioClientSupport.startMdClient("localhost", mdPort, "BTICKMD", VENUE, aeronDirectory,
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

    @BeforeEach
    void binaryTicks() throws Exception {
        tick(AAPL, TICK_256);
        tick(MSFT, TICK_256);
    }

    @AfterEach
    void putBack() throws Exception {
        tick(AAPL, PriceScale.UNIT);
        tick(MSFT, PriceScale.UNIT);
    }

    @Test
    @DisplayName("orders at 99 point 515625 and 99 point 50390625 trade and are reported exactly")
    void ordersAt99Point515625And99Point50390625TradeAndAreReportedExactly() {
        marketData.subscribe("AAPL");

        String lowAsk = uniqueId();
        seller.send(limit(lowAsk, "AAPL", '2', "10", "99.50390625"), lowAsk);
        assertThat(seller.awaitExecReport(lowAsk, TIMEOUT).getString(FixTags.PRICE)).isEqualTo("99.50390625");
        String highAsk = uniqueId();
        seller.send(limit(highAsk, "AAPL", '2', "10", "99.515625"), highAsk);
        assertThat(seller.awaitExecReport(highAsk, TIMEOUT).getString(FixTags.PRICE)).isEqualTo("99.515625");

        assertThat(awaitMarketData("270=99.50390625\u0001")).as("MDEntryPx of the lower ask").isTrue();
        assertThat(awaitMarketData("270=99.515625\u0001")).as("MDEntryPx of the higher ask").isTrue();

        String buy = uniqueId();
        buyer.send(limit(buy, "AAPL", '1', "20", "99.515625"), buy);
        List<FixView> fills = awaitFills(buyer, buy, 2);

        assertThat(fills).extracting(f -> f.getString(FixTags.PRICE)).containsOnly("99.515625");
        assertThat(fills).extracting(f -> f.getString(FixTags.LAST_PX))
                .containsExactly("99.50390625", "99.515625");
        assertThat(fills.get(1).getString(FixTags.AVG_PX)).as("(10 × 99.50390625 + 10 × 99.515625) / 20")
                .isEqualTo("99.509765625");

        List<String> tcrPrices = new ArrayList<>();
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (tcrPrices.size() < 2 && System.nanoTime() < deadline) {
            tcrPrices.clear();
            for (final FixView m : dropCopy.capturedMessages()) {
                if ("AE".equals(m.msgType())) {
                    tcrPrices.add(m.getString(FixTags.LAST_PX));
                }
            }
            LockSupport.parkNanos(Duration.ofMillis(50).toNanos());
        }
        assertThat(tcrPrices).as("the TradeCaptureReports' LastPx")
                .contains("99.50390625", "99.515625");
    }

    @Test
    @DisplayName("an rfq quoted in 256 ths executes exactly")
    void anRfqQuotedIn256thsExecutesExactly() throws Exception {
        window(FieldOverride.set(WINDOW), FieldOverride.set(RfqWindowType.TIMER));
        try {
            ArtioFixTestClient dealer = seller;
            dealer.clearCaptured();
            String quoteReqId = uniqueId().substring(0, 8);
            long sent = System.nanoTime();
            buyer.send(ArtioQuoteRequestBuilder.create()
                    .quoteReqId(quoteReqId).symbol("MSFT").side('1').orderQty(100).build());
            FixView invitation = dealer.awaitMessage("R", TIMEOUT);
            dealer.clearCaptured();
            dealer.send(ArtioQuoteBuilder.create()
                    .quoteReqId(invitation.getString(FixTags.QUOTE_REQ_ID))
                    .quoteId("29001").symbol("MSFT").bidPx("99.50390625").offerPx("99.515625").orderQty(100)
                    .build());

            LockSupport.parkNanos(Math.max(0, sent + WINDOW.toNanos() + Duration.ofSeconds(1).toNanos()
                    - System.nanoTime()));
            String shown = buyer.awaitPresentedQuoteId(quoteReqId, "99.515625", TIMEOUT);
            buyer.clearCaptured();
            buyer.send(ArtioQuoteResponseBuilder.create()
                    .quoteReqId(quoteReqId).quoteId(shown).quoteRespType(1).build());

            FixView fill = buyer.awaitMessage("8", TIMEOUT);
            assertThat(fill).as("the fill against the quote").isNotNull();
            assertThat(fill.getString(FixTags.LAST_PX)).as("lifted at the offer").isEqualTo("99.515625");
            assertThat(fill.getString(FixTags.AVG_PX)).isEqualTo("99.515625");
        } finally {
            window(FieldOverride.clear(), FieldOverride.clear());
        }
    }

    @Test
    @DisplayName("ticks of 256 ths 128 ths and 64 ths are enforced and an off tick price is rejected with the reason")
    void ticksOf256ths128thsAnd64thsAreEnforcedAndAnOffTickPriceIsRejectedWithTheReason() throws Exception {
        assertThat(rejection("99.501953125")).as("1/512 on a 1/256 tick")
                .isEqualTo("Price not a multiple of tick size");
        assertThat(rejection("99.50390625")).as("on the 1/256 tick").isNull();

        tick(AAPL, PriceScale.parse("0.0078125"));
        assertThat(rejection("99.50390625")).as("1/256 on a 1/128 tick")
                .isEqualTo("Price not a multiple of tick size");
        assertThat(rejection("99.5078125")).as("on the 1/128 tick").isNull();

        tick(AAPL, PriceScale.parse("0.015625"));
        assertThat(rejection("99.5078125")).as("1/128 on a 1/64 tick")
                .isEqualTo("Price not a multiple of tick size");
        assertThat(rejection("99.515625")).as("on the 1/64 tick").isNull();
    }

    /// The reject text of an IOC buy at `price` for AAPL, or `null` if it was accepted. The price is
    /// far below any ask, so an accepted order cancels unfilled and leaves the book as it was.
    private static @Nullable String rejection(final String price) {
        String id = uniqueId();
        String low = "1" + price.substring(price.indexOf('.'));
        buyer.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id).symbol("AAPL").side('1').orderType('2').timeInForce('3')
                .quantity("1").price(low).build(), id);
        FixView report = buyer.awaitExecReport(id, TIMEOUT);
        return "8".equals(report.getString(FixTags.ORD_STATUS)) ? report.getString(FixTags.TEXT) : null;
    }

    private static boolean awaitMarketData(final String field) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            FixView snapshot;
            try {
                snapshot = marketData.awaitSnapshot("AAPL", Duration.ofSeconds(1));
            } catch (final AssertionError none) {
                continue;
            }
            if (snapshot instanceof ArtioFixView artio
                    && new String(artio.bytes(), StandardCharsets.US_ASCII).contains("\u0001" + field)) {
                return true;
            }
        }
        return false;
    }

    private static List<FixView> awaitFills(final ArtioFixTestClient client, final String clOrdId, final int count) {
        List<FixView> fills = new ArrayList<>();
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (fills.size() < count && System.nanoTime() < deadline) {
            fills.clear();
            for (final FixView m : client.capturedMessages()) {
                if ("8".equals(m.msgType()) && m.isSetField(FixTags.CL_ORD_ID)
                        && clOrdId.equals(m.getString(FixTags.CL_ORD_ID))
                        && m.getChar(FixTags.EXEC_TYPE) == 'F') {
                    fills.add(m);
                }
            }
            LockSupport.parkNanos(Duration.ofMillis(50).toNanos());
        }
        assertThat(fills).as("fills of " + clOrdId).hasSize(count);
        return fills;
    }

    private static void tick(final int instrumentId, final long tick) throws Exception {
        venue.getBean(InstrumentService.class).updateInstrument(instrumentId, new InstrumentUpdate(
                tick, null, null, null, null, null, null, null, null, null, null, null, null,
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep()), ADMIN, "binary tick test").get(5, TimeUnit.SECONDS);
    }

    private static void window(final FieldOverride<Duration> window, final FieldOverride<RfqWindowType> type)
            throws Exception {
        venue.getBean(InstrumentGroupService.class).updateGroup(GROUP, new GroupUpdate(
                null, FieldOverride.keep(), window,
                FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(),
                type, FieldOverride.keep()),
                ADMIN, "quote window for the binary tick test").get(5, TimeUnit.SECONDS);
    }

    private static Encoder limit(final String clOrdId, final String symbol, final char side, final String qty,
            final String price) {
        return ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol(symbol).side(side).orderType('2')
                .quantity(qty).price(price).build();
    }

    private static ArtioFixTestClient client(final int port, final String compId, final int inbound,
            final int outbound, final String aeronDirectory) {
        ArtioFixTestClient client = new ArtioFixTestClient("localhost", port, compId, VENUE,
                ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS, aeronDirectory);
        client.libraryStreamIds(inbound, outbound);
        client.start();
        return client;
    }

    /// Waits, without failing, until the venue has registered the drop-copy session.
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
