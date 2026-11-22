/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.api.VenueClock;
import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.session.OfflineSessions;
import com.soliscode.market.session.artiogen.builder.QuoteEncoder;
import com.soliscode.market.session.artiogen.builder.QuoteRequestEncoder;
import com.soliscode.market.session.artiogen.builder.QuoteRequestRejectEncoder;
import com.soliscode.market.session.artiogen.builder.QuoteStatusRequestEncoder;
import com.soliscode.market.test.ArtioVenueSessions;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioQuoteBuilder;
import com.soliscode.market.test.fix.builder.ArtioQuoteRequestBuilder;
import com.soliscode.market.test.fix.builder.ArtioQuoteResponseBuilder;

import io.aeron.driver.MediaDriver;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0303, T-0305: a venue of its own for the RFQ system tests over the FIX wire, with its clients
/// and the helpers the tests share (profile `topology-a-rfq-lifecycle`: quoting closes after 2 s,
/// the requester has 2 s to accept, an ExpireTime is capped at 4 s). ARTIOCLIENT1 requests;
/// ARTIOCLIENT2 and ARTIOCLIENT3 are the dealers of the profile's instruments, all but RFQNODLR.
/// Times sent to the venue are on its own clock, which [#venueNow] reads.
abstract class RfqVenueSupport {

    static final Duration TIMEOUT = Duration.ofSeconds(10);
    static final String VENUE = "MARKET";
    static final int OE_INBOUND_STREAM_ID = 13;
    static final int OE_OUTBOUND_STREAM_ID = 14;
    static final DateTimeFormatter UTC =
            DateTimeFormatter.ofPattern("yyyyMMdd-HH:mm:ss.SSS").withZone(ZoneOffset.UTC);

    static ConfigurableApplicationContext venue;
    static int oePort;
    /// T-0355: the venue's market-data port.
    static int mdPort;
    static String aeronDirectory;
    static ArtioFixTestClient requester;
    static ArtioFixTestClient dealer;
    static @Nullable ArtioFixTestClient otherDealer;

    /// Starts a venue of its own on `profiles` with ARTIOCLIENT1 as requester and ARTIOCLIENT2 and
    /// ARTIOCLIENT3 as dealers.
    ///
    /// @param profiles the Spring profiles
    /// @throws Exception if the venue does not start
    static void startVenue(final String... profiles) throws Exception {
        startVenue(profiles, new String[0]);
    }

    /// As [#startVenue(String...)], with more settings (`--key=value`).
    ///
    /// @param profiles the Spring profiles
    /// @param settings more settings
    /// @throws Exception if the venue does not start
    static void startVenue(final String[] profiles, final String... settings) throws Exception {
        oePort = SharedPortAllocator.allocate();
        mdPort = SharedPortAllocator.allocate();
        List<String> args = new ArrayList<>(List.of(
                "--market.order-entry.port=" + oePort,
                "--market.market-data.port=" + mdPort,
                "--market.drop-copy.port=" + SharedPortAllocator.allocate(),
                "--market.drop-copy.store-path=" + Files.createTempDirectory("rfq-venue-dc-"),
                "--market.transport.type=IN_PROCESS",
                "--market.persistence.enabled=false",
                "--market.metrics.enabled=false"));
        args.addAll(List.of(settings));
        venue = new SpringApplicationBuilder(MarketApplication.class)
                .bannerMode(Banner.Mode.OFF)
                .profiles(profiles)
                .web(WebApplicationType.NONE)
                .run(args.toArray(new String[0]));
        venue.getBean(MarketStateManager.class).open();
        aeronDirectory = venue.getBean(MediaDriver.class).aeronDirectoryName();
    }

    /// Logs the three clients on.
    static void logOnClients() {
        requester = client("ARTIOCLIENT1");
        dealer = client("ARTIOCLIENT2");
        otherDealer = client("ARTIOCLIENT3");
    }

    /// Logs the clients off and stops the venue.
    static void stopVenue() {
        for (final ArtioFixTestClient client : new ArtioFixTestClient[] {requester, dealer, otherDealer}) {
            if (client != null) {
                client.stop();
            }
        }
        if (venue != null) {
            venue.close();
            venue = null;
        }
    }

    /// Logs ARTIOCLIENT3 on again if a test left it off, and clears every client's capture.
    static void freshClients() {
        if (otherDealer == null) {
            otherDealer = client("ARTIOCLIENT3");
        }
        for (final ArtioFixTestClient c : new ArtioFixTestClient[] {requester, dealer, otherDealer}) {
            c.clearCaptured();
        }
    }

    static ArtioFixTestClient otherDealer() {
        ArtioFixTestClient c = otherDealer;
        if (c == null) {
            throw new IllegalStateException("ARTIOCLIENT3 is not logged on");
        }
        return c;
    }

    /// Opens an RFQ for 100 on `symbol` and returns the venue's RFQ id, from the first dealer's
    /// invitation.
    static String open(final String quoteReqId, final String symbol, final @Nullable String expireTime) {
        requester.send(request(quoteReqId, symbol, expireTime));
        requester.awaitQuoteStatus(quoteReqId, "0", TIMEOUT);
        return venueRfq(dealer, symbol);
    }

    static String venueRfq(final ArtioFixTestClient c, final String symbol) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            FixView last = null;
            for (final FixView m : c.capturedMessages()) {
                if ("R".equals(m.msgType()) && symbol.equals(m.getString(FixTags.SYMBOL))) {
                    last = m;
                }
            }
            if (last != null) {
                return last.getString(FixTags.QUOTE_REQ_ID);
            }
            LockSupport.parkNanos(20_000_000L);
        }
        throw new AssertionError("no invitation on " + symbol);
    }

    /// The first message of `type` whose `tag` is `value` (any value when `null`).
    static FixView awaitWith(final ArtioFixTestClient c, final String type, final int tag,
                                     final @Nullable String value) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            for (final FixView m : c.capturedMessages()) {
                if (type.equals(m.msgType()) && m.isSetField(tag)
                        && (value == null || value.equals(m.getString(tag)))) {
                    return m;
                }
            }
            LockSupport.parkNanos(20_000_000L);
        }
        throw new AssertionError("no " + type + " with " + tag + "=" + value);
    }

    /// T-0351: the first QuoteStatusReport about the quote `quoteId` with the QuoteStatus `status`.
    /// A dealer is told of RFQs it did not quote on by QuoteStatusReports too, so a status alone does
    /// not name its quote.
    static FixView awaitQuoteStatusOf(final ArtioFixTestClient c, final String quoteId, final String status) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            for (final FixView m : c.capturedMessages()) {
                if ("AI".equals(m.msgType()) && m.isSetField(FixTags.QUOTE_ID) && m.isSetField(297)
                        && quoteId.equals(m.getString(FixTags.QUOTE_ID)) && status.equals(m.getString(297))) {
                    return m;
                }
            }
            LockSupport.parkNanos(20_000_000L);
        }
        throw new AssertionError("no AI with 117=" + quoteId + " and 297=" + status);
    }

    static void hitAndAwaitFill(final String quoteReqId, final String venueQuote) {
        String respId = id("HIT");
        requester.send(ArtioQuoteResponseBuilder.create().quoteRespId(respId).quoteReqId(quoteReqId)
                .quoteId(venueQuote).quoteRespType(1).build());
        assertThat(awaitWith(requester, "8", FixTags.CL_ORD_ID, respId).getString(FixTags.EXEC_TYPE)).isEqualTo("F");
    }

    static QuoteRequestEncoder request(final String quoteReqId, final String symbol,
                                               final @Nullable String expireTime) {
        QuoteRequestEncoder enc = ArtioQuoteRequestBuilder.create().quoteReqId(quoteReqId).symbol(symbol)
                .side('1').orderQty(100).build();
        if (expireTime != null) {
            enc.relatedSymGroup(1).expireTime(expireTime.getBytes(StandardCharsets.US_ASCII));
        }
        return enc;
    }

    static QuoteEncoder quote(final String venueRfq, final String symbol, final String quoteId,
                                      final String offer, final @Nullable String validUntil) {
        QuoteEncoder enc = ArtioQuoteBuilder.create().quoteReqId(venueRfq).quoteId(quoteId).symbol(symbol)
                .bidPx("1").offerPx(offer).orderQty(100).quoteType(1).build();
        if (validUntil != null) {
            enc.validUntilTime(validUntil.getBytes(StandardCharsets.US_ASCII));
        }
        return enc;
    }

    static QuoteRequestRejectEncoder pass(final String venueRfq, final String symbol) {
        QuoteRequestRejectEncoder enc = new QuoteRequestRejectEncoder();
        enc.quoteReqID(venueRfq);
        enc.quoteRequestRejectReason(10);
        enc.relatedSymGroup(1).instrument().symbol(symbol);
        return enc;
    }

    static QuoteStatusRequestEncoder statusRequest(final String id, final String symbol,
                                                           final String quoteId) {
        QuoteStatusRequestEncoder enc = new QuoteStatusRequestEncoder();
        enc.quoteStatusReqID(id);
        enc.instrument().symbol(symbol);
        if (!quoteId.isEmpty()) {
            enc.quoteID(quoteId);
        }
        return enc;
    }

    static long venueNow() {
        return venue.getBean(VenueClock.class).millis();
    }

    static String utc(final long epochMillis) {
        return UTC.format(Instant.ofEpochMilli(epochMillis));
    }

    static ArtioFixTestClient client(final String compId) {
        ArtioFixTestClient client = new ArtioFixTestClient("localhost", oePort, compId, VENUE,
                ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS, aeronDirectory);
        client.libraryStreamIds(OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID);
        client.start();
        ArtioVenueSessions.awaitAcquired(venue, VENUE, compId, TIMEOUT);
        return client;
    }

    static String id(final String prefix) {
        return prefix + UUID.randomUUID().toString().substring(0, 8);
    }

    static void awaitHeld(final String compId) {
        OfflineSessions offline = venue.getBean(OfflineSessions.class);
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (!offline.participants().contains(compId)) {
            assertThat(System.nanoTime()).as("%s's session is held offline", compId).isLessThan(deadline);
            LockSupport.parkNanos(10_000_000L);
        }
    }

    @SuppressWarnings("unchecked")
    static int dealerIdOf(final String compId) {
        Integer id = ((Map<String, Integer>) venue.getBean("dealerIdMap", Map.class)).get(compId);
        if (id == null) {
            throw new IllegalStateException("no dealer id for " + compId);
        }
        return id;
    }

    /// The first QuoteStatusReport or QuoteRequestReject naming `quoteReqId`.
    static FixView awaitEither(final ArtioFixTestClient c, final String quoteReqId) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            for (final FixView m : c.capturedMessages()) {
                if (("AI".equals(m.msgType()) || "AG".equals(m.msgType())) && m.isSetField(FixTags.QUOTE_REQ_ID)
                        && quoteReqId.equals(m.getString(FixTags.QUOTE_REQ_ID))) {
                    return m;
                }
            }
            LockSupport.parkNanos(20_000_000L);
        }
        throw new AssertionError("no answer to " + quoteReqId);
    }
}
