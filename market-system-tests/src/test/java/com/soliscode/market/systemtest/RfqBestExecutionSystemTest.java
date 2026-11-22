/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import com.soliscode.market.admin.rfq.AdminRfqRestController;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioQuoteResponseBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0309 (RQ-9, Feature 011 design "The best-execution record"): over the FIX wire, each RFQ's
/// competition is kept in audit and exported by the admin API (its controller, as the venue wires it:
/// this venue runs without a web server): every quote with its times and ranks, the cover, the dealers
/// asked and answering, the time in competition, and the ids the clients used.
///
/// Profile `topology-a-rfq-dealer-selection` (SDALL: every dealer logged on): Alpha's ARTIOCLIENT1
/// requests; Beta (ARTIOCLIENT2, ARTIOCLIENT2B), Gamma (CODCLIENT1) and Epsilon (ARTIOCLIENT3) deal.
@Tag("system")
class RfqBestExecutionSystemTest extends RfqVenueSupport {

    private static final Duration RECORDED = Duration.ofSeconds(10);

    private static ArtioFixTestClient beta2;
    private static ArtioFixTestClient gamma;

    @BeforeAll
    static void startTheVenue() throws Exception {
        startVenue(new String[] {"topology-a", "topology-a-rfq-dealer-selection"},
                "--market.eod.output-dir=" + Files.createTempDirectory("rfq-best-execution-"));
        logOnClients();
        beta2 = client("ARTIOCLIENT2B");
        gamma = client("CODCLIENT1");
    }

    @AfterAll
    static void stopTheVenue() {
        for (final ArtioFixTestClient c : new ArtioFixTestClient[] {beta2, gamma}) {
            if (c != null) {
                c.stop();
            }
        }
        stopVenue();
    }

    @BeforeEach
    void clearCaptured() {
        freshClients();
        beta2.clearCaptured();
        gamma.clearCaptured();
    }

    /// Three firms' four sessions are asked; Beta quotes 52 and revises to 51, Epsilon quotes 50,
    /// Gamma passes, Beta's second session says nothing; the requester lifts 51. The record lists the
    /// three quotes in arrival order with their ends and ranks, the cover (50, the best offer not
    /// taken), four dealers asked across three firms, three answering, and the clients' ids.
    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("an rfqs competition is kept and exported with every quote the cover and the dealers")
    void anRfqsCompetitionIsKeptAndExportedWithEveryQuoteTheCoverAndTheDealers() {
        String quoteReqId = id("BX");
        String rfq = open(quoteReqId, "SDALL", null);
        String first = id("b1");
        String revised = id("b2");
        String best = id("e1");
        dealer.send(quote(rfq, "SDALL", first, "52", null));
        requester.awaitPresentedQuoteId(quoteReqId, "52", TIMEOUT);
        dealer.send(quote(rfq, "SDALL", revised, "51", null));
        // Each quote is shown before the next is sent, so that the arrival order is the one asserted.
        String taken = requester.awaitPresentedQuoteId(quoteReqId, "51", TIMEOUT);
        otherDealer().send(quote(rfq, "SDALL", best, "50", null));
        // Gamma passes; its status request says so, so the pass is taken before the acceptance.
        gamma.send(pass(rfq, "SDALL"));
        String statusId = id("ST");
        gamma.send(statusRequest(statusId, "SDALL", ""));
        awaitWith(gamma, "AI", 297, "11");
        requester.awaitPresentedQuoteId(quoteReqId, "50", TIMEOUT);
        String hit = id("HIT");
        requester.send(ArtioQuoteResponseBuilder.create().quoteRespId(hit).quoteReqId(quoteReqId)
                .quoteId(taken).quoteRespType(1).build());
        FixView fill = awaitWith(requester, "8", FixTags.CL_ORD_ID, hit);
        LocalDate tradeDate = LocalDate.parse(fill.getString(75), DateTimeFormatter.BASIC_ISO_DATE);

        Map<String, Object> record = awaitRecord(rfq);

        assertThat(record).containsEntry("venueRfqId", rfq).containsEntry("outcome", "TRADED")
                .containsEntry("side", "BUY").containsEntry("quantity", 100L)
                .containsEntry("coverPrice", new BigDecimal("50")).containsEntry("dealersAsked", 4)
                .containsEntry("firmsAsked", 3).containsEntry("dealersAnswering", 3)
                .containsEntry("dealersQuoting", 2).containsEntry("dealersPassing", 1)
                .containsEntry("incomplete", false).containsEntry("quotesNotListed", 0)
                .containsEntry("selectionStrategy", "BEST_PRICE");
        Map<String, Object> requesterIds = (Map<String, Object>) record.get("requester");
        assertThat(requesterIds).containsEntry("compId", "ARTIOCLIENT1").containsEntry("quoteReqId", quoteReqId);
        Map<String, Object> trade = (Map<String, Object>) record.get("trade");
        assertThat(trade).containsEntry("price", new BigDecimal("51")).containsEntry("quantity", 100L);
        long open = (Long) record.get("openTimeMs");
        long end = (Long) record.get("endTimeMs");
        assertThat(open).isPositive();
        assertThat(end).isGreaterThanOrEqualTo(open);
        assertThat(record.get("timeInCompetitionMs")).isEqualTo(end - open);

        List<Map<String, Object>> quotes = (List<Map<String, Object>>) record.get("quotes");
        assertThat(quotes).extracting(q -> q.get("dealerQuoteId")).containsExactly(first, revised, best);
        assertThat(quotes).extracting(q -> q.get("end")).containsExactly("REPLACED", "EXECUTED", "STANDING");
        assertThat(quotes).extracting(q -> q.get("offerRank")).containsExactly(0, 2, 1);
        assertThat(quotes).extracting(q -> q.get("strategyRank")).containsExactly(0, 2, 1);
        assertThat(quotes).extracting(q -> q.get("dealerCompId"))
                .containsExactly("ARTIOCLIENT2", "ARTIOCLIENT2", "ARTIOCLIENT3");
        assertThat(quotes.get(1).get("venueQuoteId")).isEqualTo(taken);
        assertThat(record.get("coverQuoteId")).isEqualTo(quotes.get(2).get("quoteId"));
        for (final Map<String, Object> q : quotes) {
            long received = (Long) q.get("receivedTimeMs");
            assertThat(received).isBetween(open, end);
        }
        // The revision ended the first quote when it arrived.
        assertThat(quotes.get(0).get("endedTimeMs")).isEqualTo(quotes.get(1).get("receivedTimeMs"));

        List<Map<String, Object>> dealers = (List<Map<String, Object>>) record.get("dealers");
        assertThat(dealers).hasSize(4);
        assertThat(dealers).filteredOn(d -> "CODCLIENT1".equals(d.get("compId"))).singleElement()
                .satisfies(d -> assertThat(d).containsEntry("passed", true).containsEntry("quoted", false));
        assertThat(dealers).filteredOn(d -> "ARTIOCLIENT2B".equals(d.get("compId"))).singleElement()
                .satisfies(d -> assertThat(d).containsEntry("passed", false).containsEntry("quoted", false)
                        .containsEntry("firstResponseTimeMs", 0L));

        // The date export lists it.
        assertThat(recordsOf(tradeDate))
                .anySatisfy(r -> assertThat(r).containsEntry("venueRfqId", rfq));
    }

    /// An RFQ no dealer quotes ends when quoting closes; its record has no quote, no trade and no
    /// cover, and every dealer asked, none answering.
    @Test
    @DisplayName("an rfq that expires is kept with no quote no trade and no cover")
    void anRfqThatExpiresIsKeptWithNoQuoteNoTradeAndNoCover() {
        String quoteReqId = id("BXE");
        String rfq = open(quoteReqId, "SDALL", null);
        requester.awaitQuoteStatus(quoteReqId, "7", TIMEOUT);

        Map<String, Object> record = awaitRecord(rfq);

        assertThat(record).containsEntry("outcome", "EXPIRED").containsEntry("trade", null)
                .containsEntry("coverPrice", null).containsEntry("dealersAsked", 4)
                .containsEntry("dealersAnswering", 0).containsEntry("endText", "No tradeable quotes received");
        assertThat((List<?>) record.get("quotes")).isEmpty();
        assertThat((Long) record.get("quotingClosedTimeMs")).isPositive();
    }

    /// An id the venue never used is not found, and a malformed one is refused.
    @Test
    @DisplayName("an unknown rfq is 404 and a malformed id is 400")
    void anUnknownRfqIs404AndAMalformedIdIs400() {
        AdminRfqRestController admin = venue.getBean(AdminRfqRestController.class);

        assertThat(admin.bestExecution("R999999999").getStatusCode().value()).isEqualTo(404);
        assertThat(admin.bestExecution("not-an-id").getStatusCode().value()).isEqualTo(400);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> awaitRecord(final String venueRfqId) {
        AdminRfqRestController admin = venue.getBean(AdminRfqRestController.class);
        long deadline = System.nanoTime() + RECORDED.toNanos();
        ResponseEntity<?> response = admin.bestExecution(venueRfqId);
        while (response.getStatusCode().value() == 404 && System.nanoTime() < deadline) {
            LockSupport.parkNanos(20_000_000L);
            response = admin.bestExecution(venueRfqId);
        }
        assertThat(response.getStatusCode().value()).as("the record of %s", venueRfqId).isEqualTo(200);
        return (Map<String, Object>) response.getBody();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> recordsOf(final LocalDate date) {
        ResponseEntity<?> response = venue.getBean(AdminRfqRestController.class)
                .bestExecutionForDate(date.toString(), null, null);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        return (List<Map<String, Object>>) ((Map<String, Object>) response.getBody()).get("records");
    }
}
