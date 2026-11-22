/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;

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
import com.soliscode.market.api.RfqDisclosure;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.standard.artiogen.builder.QuoteResponseEncoder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0313 (RQ-13, Feature 011 Rule RF-AN, api-contracts "Who is named") over the FIX wire: under each
/// disclosure model, the Parties (453) on every RFQ message each side gets. Under `FULL_DISCLOSURE` the
/// dealer's invitation and its status answer name the requester's firm (PartyRole 13), the Quote and
/// the requester's status answer name the dealer's (35), and the fills name the other side (35 to the
/// requester, 17 to the dealer); under `POST_TRADE` only the fills; under `ANONYMOUS` nothing. Then the
/// anonymous minimum, a disclosed list invited `WHOLE_LIST`, a list mixing models, and a runtime change
/// of an instrument's model.
///
/// Profile `topology-a-rfq-disclosure`: Alpha (1, ARTIOCLIENT1) requests; Beta (2, ARTIOCLIENT2),
/// Epsilon (5, ARTIOCLIENT3) and Gamma (3, CODCLIENT1) deal. DSFULL is disclosed by its own setting,
/// DSGROUP by its group's, DSPOST is post-trade, DSANON and DSRUN take the venue's ANONYMOUS; DSMIN3
/// needs 3 dealer firms and lists 2, DSMIN3OK lists 3. Lists are invited `WHOLE_LIST`.
@Tag("system")
class RfqDisclosureSystemTest extends RfqListSupport {

    private static final String ALPHA = "1";
    private static final String BETA = "2";
    private static final String EPSILON = "5";
    private static final int PARTY_ID = 448;
    private static final int PARTY_ID_SOURCE = 447;
    private static final int PARTY_ROLE = 452;
    private static final int QUOTE_STATUS_REQ_ID = 649;
    private static final Duration QUIET = Duration.ofMillis(500);
    /// The instrument whose model the runtime test changes.
    private static final int DSRUN = 67;

    private static ArtioFixTestClient gamma;

    @BeforeAll
    static void startTheVenue() throws Exception {
        startVenue(new String[] {"topology-a", "topology-a-rfq-disclosure"}, "--market.rfq.list.invitation=WHOLE_LIST",
                "--market.rfq.list.max-lines=10");
        logOnClients();
        gamma = client("CODCLIENT1");
    }

    @AfterAll
    static void stopTheVenue() {
        if (gamma != null) {
            gamma.stop();
        }
        stopVenue();
    }

    @BeforeEach
    void clearCaptured() {
        freshClients();
        gamma.clearCaptured();
    }

    /// What the flow found: the RFQ's ids, and the ids of the status requests.
    private record Flow(String quoteReqId, String venueRfq, String requesterStatus, String dealerStatus) { }

    /// Runs an RFQ on `symbol` to its trade: both dealers quote, each side asks for its status, the
    /// requester hits ARTIOCLIENT2's quote, and both fills arrive.
    private static Flow trade(final String symbol) {
        String quoteReqId = id("DQ");
        String venueRfq = open(quoteReqId, symbol, null);
        venueRfq(otherDealer(), symbol);
        String betaQuote = id("QB");
        dealer.send(quote(venueRfq, symbol, betaQuote, "10", null));
        otherDealer().send(quote(venueRfq, symbol, id("QE"), "11", null));
        awaitQuoteStatusOf(dealer, betaQuote, "0");
        String shown = awaitShownAt(quoteReqId, "10");
        awaitShownAt(quoteReqId, "11");

        String requesterStatus = id("SR");
        requester.send(statusRequest(requesterStatus, symbol, ""));
        awaitAnswers(requester, requesterStatus, 3);
        String dealerStatus = id("SD");
        dealer.send(statusRequest(dealerStatus, symbol, ""));
        awaitAnswers(dealer, dealerStatus, 2);

        String respId = id("HIT");
        QuoteResponseEncoder hit = accept(respId, shown, symbol, '1', 100);
        requester.send(hit);
        assertThat(awaitWith(requester, "8", FixTags.CL_ORD_ID, respId).getString(FixTags.EXEC_TYPE)).isEqualTo("F");
        assertThat(awaitWith(dealer, "8", FixTags.CL_ORD_ID, betaQuote).getString(FixTags.EXEC_TYPE)).isEqualTo("F");
        LockSupport.parkNanos(QUIET.toNanos());
        return new Flow(quoteReqId, venueRfq, requesterStatus, dealerStatus);
    }

    /// The venue's QuoteID of the quote shown to the requester with OfferPx `offer`.
    private static String awaitShownAt(final String quoteReqId, final String offer) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            for (final FixView m : requester.capturedMessages()) {
                if ("S".equals(m.msgType()) && quoteReqId.equals(m.getString(FixTags.QUOTE_REQ_ID))
                        && m.isSetField(133) && Double.parseDouble(m.getString(133)) == Double.parseDouble(offer)) {
                    return m.getString(FixTags.QUOTE_ID);
                }
            }
            LockSupport.parkNanos(20_000_000L);
        }
        throw new AssertionError("no quote shown at " + offer + " on " + quoteReqId);
    }

    private static void awaitAnswers(final ArtioFixTestClient c, final String statusReqId, final int count) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            if (answers(c, statusReqId).size() >= count) {
                return;
            }
            LockSupport.parkNanos(20_000_000L);
        }
        throw new AssertionError("fewer than " + count + " answers to " + statusReqId);
    }

    private static List<FixView> answers(final ArtioFixTestClient c, final String statusReqId) {
        List<FixView> found = new ArrayList<>();
        for (final FixView m : c.capturedMessages()) {
            if ("AI".equals(m.msgType()) && m.isSetField(QUOTE_STATUS_REQ_ID)
                    && statusReqId.equals(m.getString(QUOTE_STATUS_REQ_ID))) {
                found.add(m);
            }
        }
        return found;
    }

    /// The party a message names, "id/source/role", or `null` when it names none.
    private static @Nullable String party(final FixView m) {
        List<String> ids = m.getAll(PARTY_ID);
        if (ids.isEmpty()) {
            return null;
        }
        assertThat(ids).as("one party on %s", m).hasSize(1);
        return ids.get(0) + "/" + m.getString(PARTY_ID_SOURCE) + "/" + m.getString(PARTY_ROLE);
    }

    /// Checks the party of every RFQ message `c` got: what `expected` says for it, `null` for none.
    private static void assertParties(final ArtioFixTestClient c,
                                      final Function<FixView, @Nullable String> expected) {
        int checked = 0;
        for (final FixView m : c.capturedMessages()) {
            if (RFQ_MESSAGES.contains(m.msgType())) {
                assertThat(party(m)).as("%s to %s: %s", m.msgType(), c.senderCompId(), m).isEqualTo(expected.apply(m));
                checked++;
            }
        }
        assertThat(checked).as("RFQ messages to %s", c.senderCompId()).isPositive();
    }

    private static boolean isFill(final FixView m) {
        return "8".equals(m.msgType()) && "F".equals(m.getString(FixTags.EXEC_TYPE));
    }

    private static boolean answersAbout(final FixView m, final String statusReqId, final String quoteIdPrefix) {
        return "AI".equals(m.msgType()) && m.isSetField(QUOTE_STATUS_REQ_ID)
                && statusReqId.equals(m.getString(QUOTE_STATUS_REQ_ID))
                && m.getString(FixTags.QUOTE_ID).startsWith(quoteIdPrefix);
    }

    @Test
    @DisplayName("full disclosure names each side to the other on the invitation the quote the answers and the fills")
    void fullDisclosureNamesEachSideToTheOtherOnTheInvitationTheQuoteTheAnswersAndTheFills() {
        Flow flow = trade("DSFULL");

        assertParties(requester, m -> "S".equals(m.msgType())
                ? (Double.parseDouble(m.getString(133)) == 10d ? BETA : EPSILON) + "/D/35"
                : answersAbout(m, flow.requesterStatus(), "Q") ? quoteDealer(m) + "/D/35"
                : isFill(m) ? BETA + "/D/35" : null);
        assertParties(dealer, m -> "R".equals(m.msgType()) || answersAbout(m, flow.dealerStatus(), "R")
                ? ALPHA + "/D/13" : isFill(m) ? ALPHA + "/D/17" : null);
        assertParties(otherDealer(), m -> "R".equals(m.msgType()) ? ALPHA + "/D/13" : null);
        assertEveryRfqMessageIsStandard();
    }

    /// The dealer of a quote the requester's status answer restates, by its offer.
    private static String quoteDealer(final FixView m) {
        return Double.parseDouble(m.getString(133)) == 10d ? BETA : EPSILON;
    }

    @Test
    @DisplayName("post trade names each side only on the fills")
    void postTradeNamesEachSideOnlyOnTheFills() {
        trade("DSPOST");

        assertParties(requester, m -> isFill(m) ? BETA + "/D/35" : null);
        assertParties(dealer, m -> isFill(m) ? ALPHA + "/D/17" : null);
        assertParties(otherDealer(), m -> null);
        assertEveryRfqMessageIsStandard();
    }

    @Test
    @DisplayName("anonymous names no one on any message")
    void anonymousNamesNoOneOnAnyMessage() {
        trade("DSANON");

        assertParties(requester, m -> null);
        assertParties(dealer, m -> null);
        assertParties(otherDealer(), m -> null);
    }

    @Test
    @DisplayName("an instrument takes its groups model")
    void anInstrumentTakesItsGroupsModel() {
        String quoteReqId = id("DG");
        String venueRfq = open(quoteReqId, "DSGROUP", null);

        FixView invitation = awaitWith(dealer, "R", FixTags.QUOTE_REQ_ID, venueRfq);
        assertThat(party(invitation)).isEqualTo(ALPHA + "/D/13");
    }

    // --- the anonymous minimum ---

    @Test
    @DisplayName("an anonymous request reaching fewer dealer firms than its minimum is refused")
    void anAnonymousRequestReachingFewerDealerFirmsThanItsMinimumIsRefused() {
        String quoteReqId = id("DM");
        requester.send(request(quoteReqId, "DSMIN3", null));

        FixView reject = awaitWith(requester, "AG", FixTags.QUOTE_REQ_ID, quoteReqId);
        assertThat(reject.getString(REJECT_REASON)).isEqualTo("8");
        assertThat(reject.getString(FixTags.TEXT))
                .isEqualTo("Too few dealers for an anonymous request: 2 can be asked, at least 3 are needed");
        assertNone(dealer, "R", quoteReqId, QUIET.toMillis());
    }

    @Test
    @DisplayName("an anonymous request reaching its minimum opens and names no one")
    void anAnonymousRequestReachingItsMinimumOpensAndNamesNoOne() {
        String quoteReqId = id("DK");
        open(quoteReqId, "DSMIN3OK", null);

        for (final ArtioFixTestClient c : List.of(dealer, otherDealer(), gamma)) {
            assertThat(party(awaitInvitation(c, "DSMIN3OK"))).as(c.senderCompId()).isNull();
        }
    }

    // --- lists ---

    @Test
    @DisplayName("a disclosed list invited as a whole names the requester in every entry")
    void aDisclosedListInvitedAsAWholeNamesTheRequesterInEveryEntry() {
        String quoteReqId = id("DL");
        requester.send(list(quoteReqId, new Line("DSFULL", '1', 100), new Line("DSGROUP", '1', 100)));

        FixView invitation = awaitInvitation(dealer, "DSGROUP");
        assertThat(invitation.getAll(FixTags.SYMBOL)).containsExactly("DSFULL", "DSGROUP");
        assertThat(invitation.getAll(PARTY_ID)).containsExactly(ALPHA, ALPHA);
        assertThat(invitation.getAll(PARTY_ROLE)).containsExactly("13", "13");
        assertEveryRfqMessageIsStandard();
    }

    @Test
    @DisplayName("a list mixing models is refused as a whole")
    void aListMixingModelsIsRefusedAsAWhole() {
        String quoteReqId = id("DX");
        requester.send(list(quoteReqId, new Line("DSFULL", '1', 100), new Line("DSPOST", '1', 100)));

        FixView reject = awaitWith(requester, "AG", FixTags.QUOTE_REQ_ID, quoteReqId);
        assertThat(reject.getString(REJECT_REASON)).isEqualTo("99");
        assertThat(reject.getString(146)).as("every line").isEqualTo("2");
        assertThat(reject.getString(FixTags.TEXT)).isEqualTo("Line 2: lines 1 and 2 have different disclosure models");
        assertNone(dealer, "R", quoteReqId, QUIET.toMillis());
    }

    // --- runtime ---

    @Test
    @DisplayName("a runtime change of an instruments model applies to the next rfq")
    void aRuntimeChangeOfAnInstrumentsModelAppliesToTheNextRfq() throws Exception {
        InstrumentService instruments = venue.getBean(InstrumentService.class);
        Principal operator = new Principal("op", Set.of("VENUE_OPERATOR"), "T-0313");
        String before = open(id("DR"), "DSRUN", null);
        assertThat(party(awaitWith(dealer, "R", FixTags.QUOTE_REQ_ID, before))).isNull();

        instruments.updateInstrument(DSRUN, model(RfqDisclosure.FULL_DISCLOSURE), operator, "T-0313").get();
        try {
            String after = open(id("DR"), "DSRUN", null);
            assertThat(party(awaitWith(dealer, "R", FixTags.QUOTE_REQ_ID, after))).isEqualTo(ALPHA + "/D/13");
        } finally {
            instruments.updateInstrument(DSRUN, model(null), operator, "T-0313").get();
        }
    }

    private static InstrumentUpdate model(final @Nullable RfqDisclosure disclosure) {
        return new InstrumentUpdate(null, null, null, null, null, null, null, null, null, null, null, null, null,
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(),
                disclosure != null ? FieldOverride.set(disclosure) : FieldOverride.clear(), FieldOverride.keep());
    }
}
