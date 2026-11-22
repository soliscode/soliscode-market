/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.ResponseEntity;

import com.soliscode.market.admin.rfq.AdminRfqRestController;
import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.test.ArtioVenueSessions;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioQuoteBuilder;
import com.soliscode.market.test.fix.builder.ArtioQuoteRequestBuilder;
import com.soliscode.market.test.fix.standard.artiogen.builder.QuoteRequestEncoder;

import io.aeron.driver.MediaDriver;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0303 (RQ-3, Feature 011 Rule TE-2) over the FIX wire: AUTO_BEST, on a venue of its own
/// (profiles `topology-a-rfq-lifecycle` and `topology-a-rfq-auto-best`; quoting closes after 2 s).
@Tag("system")
class RfqAutoBestSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final String VENUE = "MARKET";
    private static final int OE_INBOUND_STREAM_ID = 13;
    private static final int OE_OUTBOUND_STREAM_ID = 14;

    private static ConfigurableApplicationContext venue;
    private static int oePort;
    private static String aeronDirectory;
    private static ArtioFixTestClient requester;
    private static ArtioFixTestClient dealer;
    private static ArtioFixTestClient otherDealer;

    @BeforeAll
    static void startTheVenue() throws Exception {
        oePort = SharedPortAllocator.allocate();
        venue = new SpringApplicationBuilder(MarketApplication.class)
                .bannerMode(Banner.Mode.OFF)
                .profiles("topology-a", "topology-a-rfq-lifecycle", "topology-a-rfq-auto-best")
                .web(WebApplicationType.NONE)
                .run(
                        "--market.order-entry.port=" + oePort,
                        "--market.market-data.port=" + SharedPortAllocator.allocate(),
                        "--market.drop-copy.port=" + SharedPortAllocator.allocate(),
                        "--market.drop-copy.store-path=" + Files.createTempDirectory("rfq-auto-best-dc-"),
                        "--market.transport.type=IN_PROCESS",
                        "--market.persistence.enabled=false",
                        "--market.metrics.enabled=false");
        venue.getBean(MarketStateManager.class).open();
        aeronDirectory = venue.getBean(MediaDriver.class).aeronDirectoryName();
        requester = client("ARTIOCLIENT1");
        dealer = client("ARTIOCLIENT2");
        otherDealer = client("ARTIOCLIENT3");
    }

    @BeforeEach
    void clearCaptured() {
        for (final ArtioFixTestClient c : new ArtioFixTestClient[] {requester, dealer, otherDealer}) {
            c.clearCaptured();
        }
    }

    @AfterAll
    static void stopTheVenue() {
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

    /// Feature 011 Rule TE-2: when quoting closes on the timer the venue executes against the best
    /// quote. Both sides get their fills, the other dealer is told it was done away, and the
    /// requester, which may not accept a quote itself, is shown none.
    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("the venue executes against the best quote when quoting closes")
    void theVenueExecutesAgainstTheBestQuoteWhenQuotingCloses() {
        String quoteReqId = "AB" + UUID.randomUUID().toString().substring(0, 8);
        requester.send(ArtioQuoteRequestBuilder.create().quoteReqId(quoteReqId).symbol("RFQLIVE")
                .side('1').orderQty(100).build());
        requester.awaitQuoteStatus(quoteReqId, "0", TIMEOUT);
        String venueRfq = RfqScenarios.invitation(dealer, "RFQLIVE", TIMEOUT).getString(FixTags.QUOTE_REQ_ID);
        RfqScenarios.invitation(otherDealer, "RFQLIVE", TIMEOUT);

        String worse = "W" + UUID.randomUUID().toString().substring(0, 8);
        String best = "B" + UUID.randomUUID().toString().substring(0, 8);
        dealer.send(ArtioQuoteBuilder.create().quoteReqId(venueRfq).quoteId(worse).symbol("RFQLIVE")
                .bidPx("1").offerPx("12").orderQty(100).quoteType(1).build());
        otherDealer.send(ArtioQuoteBuilder.create().quoteReqId(venueRfq).quoteId(best).symbol("RFQLIVE")
                .bidPx("1").offerPx("11").orderQty(100).quoteType(1).build());

        FixView fill = RfqScenarios.awaitWith(requester, "8", FixTags.CL_ORD_ID, quoteReqId, TIMEOUT);
        assertThat(fill.getString(FixTags.EXEC_TYPE)).isEqualTo("F");
        assertThat(fill.getString(FixTags.LAST_PX)).isEqualTo("11");
        assertThat(fill.getString(FixTags.CL_ORD_ID)).as("the requester's QuoteReqID").isEqualTo(quoteReqId);
        assertThat(RfqScenarios.awaitWith(otherDealer, "8", FixTags.CL_ORD_ID, best, TIMEOUT)
                .getString(FixTags.EXEC_TYPE)).isEqualTo("F");
        assertThat(RfqScenarios.awaitWith(dealer, "AJ", FixTags.QUOTE_ID, worse, TIMEOUT).getString(694))
                .as("Done Away").isEqualTo("5");
        assertThat(requester.capturedMessages()).noneMatch(m -> "S".equals(m.msgType()));

        // T-0309 (RQ-9): its best-execution record: AUTO_BEST, the best quote executed, the other the
        // cover, both ranked, though the requester was shown neither.
        Map<String, Object> record = awaitRecord(venueRfq);
        assertThat(record).containsEntry("executionMode", "AUTO_BEST").containsEntry("outcome", "TRADED")
                .containsEntry("coverPrice", new BigDecimal("12")).containsEntry("dealersQuoting", 2);
        List<Map<String, Object>> quotes = (List<Map<String, Object>>) record.get("quotes");
        assertThat(quotes).filteredOn(q -> best.equals(q.get("dealerQuoteId"))).singleElement()
                .satisfies(q -> assertThat(q).containsEntry("end", "EXECUTED").containsEntry("offerRank", 1)
                        .containsEntry("strategyRank", 1));
        assertThat(quotes).filteredOn(q -> worse.equals(q.get("dealerQuoteId"))).singleElement()
                .satisfies(q -> assertThat(q).containsEntry("end", "STANDING").containsEntry("offerRank", 2));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> awaitRecord(final String venueRfqId) {
        AdminRfqRestController admin = venue.getBean(AdminRfqRestController.class);
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        ResponseEntity<?> response = admin.bestExecution(venueRfqId);
        while (response.getStatusCode().value() == 404 && System.nanoTime() < deadline) {
            LockSupport.parkNanos(20_000_000L);
            response = admin.bestExecution(venueRfqId);
        }
        assertThat(response.getStatusCode().value()).as("the record of %s", venueRfqId).isEqualTo(200);
        return (Map<String, Object>) response.getBody();
    }

    /// AC-RFQ-16: with `allow-dealer-quote-update: false` a dealer's second quote is refused.
    @Test
    @DisplayName("a revision is refused when revisions are off")
    void aRevisionIsRefusedWhenRevisionsAreOff() {
        String quoteReqId = "RV" + UUID.randomUUID().toString().substring(0, 8);
        requester.send(ArtioQuoteRequestBuilder.create().quoteReqId(quoteReqId).symbol("RFQPASS")
                .side('1').orderQty(100).build());
        requester.awaitQuoteStatus(quoteReqId, "0", TIMEOUT);
        String venueRfq = RfqScenarios.invitation(dealer, "RFQPASS", TIMEOUT).getString(FixTags.QUOTE_REQ_ID);
        String first = "F" + UUID.randomUUID().toString().substring(0, 8);
        String second = "S" + UUID.randomUUID().toString().substring(0, 8);
        dealer.send(ArtioQuoteBuilder.create().quoteReqId(venueRfq).quoteId(first).symbol("RFQPASS")
                .bidPx("1").offerPx("12").orderQty(100).quoteType(1).build());
        RfqScenarios.awaitWith(dealer, "AI", FixTags.QUOTE_ID, first, TIMEOUT);

        dealer.send(ArtioQuoteBuilder.create().quoteReqId(venueRfq).quoteId(second).symbol("RFQPASS")
                .bidPx("1").offerPx("11").orderQty(100).quoteType(1).build());

        FixView refused = RfqScenarios.awaitWith(dealer, "AI", FixTags.QUOTE_ID, second, TIMEOUT);
        assertThat(refused.getString(297)).isEqualTo("5");
        assertThat(refused.getString(FixTags.TEXT)).isEqualTo("Duplicate quote; updates not allowed");
        // The first quote stands: the venue executes it when quoting closes, which frees the RFQ's room.
        assertThat(RfqScenarios.awaitWith(requester, "8", FixTags.CL_ORD_ID, quoteReqId, TIMEOUT)
                .getString(FixTags.LAST_PX)).isEqualTo("12");
    }

    /// AC-RFQ-87: with the venue's room for live RFQs (`max-concurrent-rfqs`, 2 here) taken, a
    /// further request is refused (658=99, "RFQ capacity exceeded"). Every test here leaves no RFQ
    /// live, so the room is empty when this one starts.
    @Test
    @DisplayName("a request beyond the venues capacity is refused")
    void aRequestBeyondTheVenuesCapacityIsRefused() {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            String quoteReqId = "CAP" + i + UUID.randomUUID().toString().substring(0, 6);
            ids.add(quoteReqId);
            requester.send(ArtioQuoteRequestBuilder.create().quoteReqId(quoteReqId).symbol("RFQPASS")
                    .side('1').orderQty(100).build());
            answerTo(quoteReqId);
        }
        assertThat(answerTo(ids.get(0)).getString(297)).as("the first fits").isEqualTo("0");
        assertThat(answerTo(ids.get(1)).getString(297)).as("the second fits").isEqualTo("0");
        FixView refused = answerTo(ids.get(2));
        assertThat(refused.msgType()).as("the third does not").isEqualTo("AG");
        assertThat(refused.getString(658)).isEqualTo("99");
        assertThat(refused.getString(FixTags.TEXT)).isEqualTo("RFQ capacity exceeded");
        // Leave the room as found: the RFQs opened end when quoting closes with no quote.
        requester.awaitQuoteStatus(ids.get(0), "7", TIMEOUT);
        requester.awaitQuoteStatus(ids.get(1), "7", TIMEOUT);
    }

    /// T-0312 (RQ-12, Feature 011 design "AUTO_BEST and two-way requests"): nothing can choose a two-way
    /// request's side when the venue accepts for the requester, so one is refused.
    @Test
    @DisplayName("a two-way request is refused under AUTO_BEST")
    void aTwoWayRequestIsRefusedUnderAutoBest() {
        String quoteReqId = "TW" + UUID.randomUUID().toString().substring(0, 8);
        QuoteRequestEncoder request = new QuoteRequestEncoder();
        request.quoteReqID(quoteReqId);
        QuoteRequestEncoder.RelatedSymGroupEncoder entry = request.relatedSymGroup(1);
        entry.instrument().symbol("RFQLIVE");
        entry.orderQtyData().orderQty(100, 0);
        requester.send(request);

        FixView refused = answerTo(quoteReqId);
        assertThat(refused.msgType()).isEqualTo("AG");
        assertThat(refused.getString(658)).isEqualTo("99");
        assertThat(refused.getString(FixTags.TEXT)).isEqualTo("A two-way request needs the requester's acceptance: "
                + "the venue executes against the best quote (AUTO_BEST)");
    }

    /// The QuoteStatusReport or QuoteRequestReject answering `quoteReqId`.
    private static FixView answerTo(final String quoteReqId) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            for (final FixView m : requester.capturedMessages()) {
                if (("AI".equals(m.msgType()) || "AG".equals(m.msgType())) && m.isSetField(FixTags.QUOTE_REQ_ID)
                        && quoteReqId.equals(m.getString(FixTags.QUOTE_REQ_ID))) {
                    return m;
                }
            }
            LockSupport.parkNanos(20_000_000L);
        }
        throw new AssertionError("no answer to " + quoteReqId);
    }

    private static ArtioFixTestClient client(final String compId) {
        ArtioFixTestClient client = new ArtioFixTestClient("localhost", oePort, compId, VENUE,
                ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS, aeronDirectory);
        client.libraryStreamIds(OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID);
        client.start();
        ArtioVenueSessions.awaitAcquired(venue, VENUE, compId, TIMEOUT);
        return client;
    }
}
