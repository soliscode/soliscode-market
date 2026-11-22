/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Set;
import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.FieldOverride;
import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.InstrumentUpdate;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.RfqQuoteLife;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.standard.artiogen.builder.QuoteEncoder;
import com.soliscode.market.test.fix.standard.artiogen.builder.QuoteRequestEncoder;
import com.soliscode.market.test.fix.standard.artiogen.builder.QuoteResponseEncoder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0361 (Feature 011 design "Timers set by the requester and the dealer", api-contracts "1. Request",
/// "3. Quote", "4. Presentation") over the FIX wire, every message in the standard FIX 4.4 dictionary. The
/// requester's ExpireTime (126) sets quoting's close within the venue's minimum and maximum, raised to the
/// one and cut to the other, and the acknowledgement's ExpireTime gives the close; a dealer's ValidUntilTime
/// (62) after the close is taken under quote life PAST_CLOSE and refused under END_AT_CLOSE, and when it
/// passes both sides are told (QuoteStatus 7).
///
/// Profile `topology-a-rfq-client-timers`: Alpha (ARTIOCLIENT1) requests; Beta (ARTIOCLIENT2) and Epsilon
/// (ARTIOCLIENT3) deal; min-timer-seconds 2, max-timer-seconds 4, timer-seconds 3. CTLIVE is PAST_CLOSE (the
/// venue's), CTEND END_AT_CLOSE by its own setting, CTGROUP by its group's; CTRUN's is changed by the test.
@Tag("system")
class RfqClientTimersSystemTest extends RfqListSupport {

    private static final int EXPIRE_TIME = 126;
    private static final int OFFER_PX = 133;
    private static final long MIN_MS = 2_000L;
    private static final long MAX_MS = 4_000L;
    private static final long WINDOW_MS = 3_000L;
    /// The instrument whose quote life the runtime test changes.
    private static final int CTRUN = 104;

    @BeforeAll
    static void startTheVenue() throws Exception {
        startVenue("topology-a", "topology-a-rfq-client-timers");
        logOnClients();
    }

    @AfterAll
    static void stopTheVenue() {
        stopVenue();
    }

    @BeforeEach
    void clearCaptured() {
        freshClients();
    }

    // --- building messages ---

    /// A buy request on `symbol` for 100, with `expireTime` as its ExpireTime when given.
    private static QuoteRequestEncoder rfq(final String quoteReqId, final String symbol,
                                           final @Nullable String expireTime) {
        QuoteRequestEncoder request = new QuoteRequestEncoder();
        request.quoteReqID(quoteReqId);
        QuoteRequestEncoder.RelatedSymGroupEncoder entry = request.relatedSymGroup(1);
        entry.instrument().symbol(symbol);
        entry.side('1');
        entry.orderQtyData().orderQty(100, 0);
        entry.quoteType(1);
        if (expireTime != null) {
            entry.expireTime(expireTime.getBytes(StandardCharsets.US_ASCII));
        }
        return request;
    }

    /// A tradeable Quote offering at 11 for the size asked, valid until `validUntil` (epoch ms).
    private static QuoteEncoder lived(final String venueRfq, final String symbol, final String quoteId,
                                      final long validUntil) {
        QuoteEncoder quote = new QuoteEncoder();
        quote.quoteReqID(venueRfq);
        quote.quoteID(quoteId);
        quote.instrument().symbol(symbol);
        quote.bidPx(9, 0);
        quote.offerPx(11, 0);
        quote.quoteType(1);
        quote.validUntilTime(utc(validUntil).getBytes(StandardCharsets.US_ASCII));
        return quote;
    }

    private static QuoteResponseEncoder hit(final String respId, final String shown, final String symbol) {
        QuoteResponseEncoder hit = new QuoteResponseEncoder();
        hit.quoteRespID(respId);
        hit.quoteID(shown);
        hit.quoteRespType(1);
        hit.instrument().symbol(symbol);
        return hit;
    }

    private static long epochMillis(final String utcTimestamp) {
        return Instant.from(UTC.parse(utcTimestamp)).toEpochMilli();
    }

    /// An open RFQ: its QuoteReqID, the venue's id as Beta knows it, and its close (epoch ms).
    private record Opened(String quoteReqId, String venueRfq, long close) { }

    private static Opened open(final String symbol) {
        String quoteReqId = id("CT");
        requester.send(rfq(quoteReqId, symbol, null));
        long close = epochMillis(requester.awaitQuoteStatus(quoteReqId, "0", TIMEOUT).getString(EXPIRE_TIME));
        return new Opened(quoteReqId, venueRfq(dealer, symbol), close);
    }

    /// The venue's QuoteID of the quote shown to the requester on `quoteReqId`.
    private static String awaitShownQuoteId(final String quoteReqId) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            for (final FixView m : requester.capturedMessages()) {
                if ("S".equals(m.msgType()) && quoteReqId.equals(m.getString(FixTags.QUOTE_REQ_ID))
                        && m.isSetField(OFFER_PX)) {
                    return m.getString(FixTags.QUOTE_ID);
                }
            }
            LockSupport.parkNanos(20_000_000L);
        }
        throw new AssertionError("no quote shown on " + quoteReqId);
    }

    /// Waits until the venue's clock is past `epochMs`.
    private static void awaitVenueTimePast(final long epochMs) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (venueNow() <= epochMs) {
            assertThat(System.nanoTime()).as("the venue's clock reaching " + epochMs).isLessThan(deadline);
            LockSupport.parkNanos(20_000_000L);
        }
    }

    /// The QuoteStatusReport about the RFQ itself (its id as QuoteID) with QuoteStatus `status`.
    private static FixView awaitRfqStatus(final ArtioFixTestClient c, final String quoteReqId, final String status) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            for (final FixView m : c.capturedMessages()) {
                if ("AI".equals(m.msgType()) && m.isSetField(FixTags.QUOTE_REQ_ID)
                        && quoteReqId.equals(m.getString(FixTags.QUOTE_REQ_ID)) && status.equals(m.getString(297))
                        && m.isSetField(FixTags.QUOTE_ID) && m.getString(FixTags.QUOTE_ID).startsWith("R")) {
                    return m;
                }
            }
            LockSupport.parkNanos(20_000_000L);
        }
        throw new AssertionError("no QuoteStatus " + status + " about the RFQ " + quoteReqId);
    }

    // --- the requester's window ---

    @Test
    @DisplayName("an expire time between the minimum and the maximum closes quoting at it")
    void anExpireTimeBetweenTheMinimumAndTheMaximumClosesQuotingAtIt() {
        String quoteReqId = id("CTW");
        String expireTime = utc(venueNow() + 3_000L);
        requester.send(rfq(quoteReqId, "CTLIVE", expireTime));

        assertThat(requester.awaitQuoteStatus(quoteReqId, "0", TIMEOUT).getString(EXPIRE_TIME))
                .as("the close asked").isEqualTo(expireTime);
        assertEveryRfqMessageIsStandard();
    }

    @Test
    @DisplayName("an expire time closer than the minimum is raised to it, and quoting closes there")
    void anExpireTimeCloserThanTheMinimumIsRaisedToItAndQuotingClosesThere() {
        String quoteReqId = id("CTR");
        long before = venueNow();
        requester.send(rfq(quoteReqId, "CTLIVE", utc(before + 1_000L)));
        FixView ack = requester.awaitQuoteStatus(quoteReqId, "0", TIMEOUT);
        long after = venueNow();

        long close = epochMillis(ack.getString(EXPIRE_TIME));
        assertThat(close).as("raised to min-timer-seconds 2").isBetween(before + MIN_MS, after + MIN_MS);
        requester.awaitQuoteStatus(quoteReqId, "7", TIMEOUT);
        assertThat(venueNow()).as("quoting closed at the minimum, not the time asked").isGreaterThanOrEqualTo(close);
        assertEveryRfqMessageIsStandard();
    }

    @Test
    @DisplayName("an expire time beyond the maximum is cut to it")
    void anExpireTimeBeyondTheMaximumIsCutToIt() {
        String quoteReqId = id("CTM");
        long before = venueNow();
        requester.send(rfq(quoteReqId, "CTLIVE", utc(before + 60_000L)));
        FixView ack = requester.awaitQuoteStatus(quoteReqId, "0", TIMEOUT);
        long after = venueNow();

        assertThat(epochMillis(ack.getString(EXPIRE_TIME))).as("cut to max-timer-seconds 4")
                .isBetween(before + MAX_MS, after + MAX_MS);
        assertEveryRfqMessageIsStandard();
    }

    @Test
    @DisplayName("a request without expire time keeps the instrument's window")
    void aRequestWithoutExpireTimeKeepsTheInstrumentsWindow() {
        long before = venueNow();
        Opened rfq = open("CTLIVE");
        long after = venueNow();

        assertThat(rfq.close()).as("timer-seconds 3").isBetween(before + WINDOW_MS, after + WINDOW_MS);
    }

    // --- the dealer's quote life ---

    @Test
    @DisplayName("under PAST_CLOSE a quote valid past the close is taken and accepted after the close")
    void underPastCloseAQuoteValidPastTheCloseIsTakenAndAcceptedAfterTheClose() {
        Opened rfq = open("CTLIVE");
        String beta = id("QB");
        dealer.send(lived(rfq.venueRfq(), "CTLIVE", beta, rfq.close() + 3_000L));
        awaitQuoteStatusOf(dealer, beta, "0");
        String shown = awaitShownQuoteId(rfq.quoteReqId());

        awaitVenueTimePast(rfq.close() + 200L);
        String respId = id("HIT");
        requester.send(hit(respId, shown, "CTLIVE"));

        FixView fill = awaitWith(requester, "8", FixTags.CL_ORD_ID, respId);
        assertThat(fill.getString(FixTags.EXEC_TYPE)).as("traded after quoting closed").isEqualTo("F");
        assertEveryRfqMessageIsStandard();
    }

    @Test
    @DisplayName("under PAST_CLOSE a quote expiring after the close is reported to both sides and ends the rfq")
    void underPastCloseAQuoteExpiringAfterTheCloseIsReportedToBothSidesAndEndsTheRfq() {
        Opened rfq = open("CTLIVE");
        otherDealer().send(pass(venueRfq(otherDealer(), "CTLIVE"), "CTLIVE"));
        String beta = id("QB");
        long validUntil = rfq.close() + 1_000L;
        dealer.send(lived(rfq.venueRfq(), "CTLIVE", beta, validUntil));
        awaitQuoteStatusOf(dealer, beta, "0");
        String shown = awaitShownQuoteId(rfq.quoteReqId());

        awaitQuoteStatusOf(dealer, beta, "7");
        assertThat(awaitWith(requester, "AI", FixTags.QUOTE_ID, shown).getString(297)).as("the requester told")
                .isEqualTo("7");
        assertThat(venueNow()).as("it lived past the close").isGreaterThanOrEqualTo(validUntil);
        assertThat(awaitRfqStatus(requester, rfq.quoteReqId(), "7").getString(FixTags.TEXT))
                .isEqualTo("All quotes expired");
        assertEveryRfqMessageIsStandard();
    }

    @Test
    @DisplayName("under END_AT_CLOSE a quote valid past the close is refused, by the instrument and by its group")
    void underEndAtCloseAQuoteValidPastTheCloseIsRefusedByTheInstrumentAndByItsGroup() {
        for (final String symbol : new String[] {"CTEND", "CTGROUP"}) {
            Opened rfq = open(symbol);
            String late = id("QB");
            dealer.send(lived(rfq.venueRfq(), symbol, late, rfq.close() + 1_000L));
            assertThat(awaitQuoteStatusOf(dealer, late, "5").getString(FixTags.TEXT)).as(symbol)
                    .isEqualTo("ValidUntilTime (62) is after the RFQ's ExpireTime");

            String inTime = id("QB");
            dealer.send(lived(rfq.venueRfq(), symbol, inTime, rfq.close()));
            awaitQuoteStatusOf(dealer, inTime, "0");
        }
        assertEveryRfqMessageIsStandard();
    }

    // --- runtime ---

    @Test
    @DisplayName("a runtime change of an instrument's quote life applies to the next rfq")
    void aRuntimeChangeOfAnInstrumentsQuoteLifeAppliesToTheNextRfq() throws Exception {
        InstrumentService instruments = venue.getBean(InstrumentService.class);
        Principal operator = new Principal("op", Set.of("VENUE_OPERATOR"), "T-0361");
        instruments.updateInstrument(CTRUN, quoteLife(FieldOverride.set(RfqQuoteLife.END_AT_CLOSE)), operator,
                "T-0361").get();
        try {
            Opened rfq = open("CTRUN");
            String late = id("QB");
            dealer.send(lived(rfq.venueRfq(), "CTRUN", late, rfq.close() + 1_000L));
            assertThat(awaitQuoteStatusOf(dealer, late, "5").getString(FixTags.TEXT))
                    .isEqualTo("ValidUntilTime (62) is after the RFQ's ExpireTime");
        } finally {
            instruments.updateInstrument(CTRUN, quoteLife(FieldOverride.clear()), operator, "T-0361").get();
        }
        freshClients(); // the next invitation on CTRUN is the only one captured
        Opened rfq = open("CTRUN");
        String late = id("QB");
        dealer.send(lived(rfq.venueRfq(), "CTRUN", late, rfq.close() + 1_000L));
        awaitQuoteStatusOf(dealer, late, "0");
    }

    private static InstrumentUpdate quoteLife(final FieldOverride<RfqQuoteLife> life) {
        return new InstrumentUpdate(null, null, null, null, null, null, null, null, null, null, null, null, null,
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), life);
    }
}
