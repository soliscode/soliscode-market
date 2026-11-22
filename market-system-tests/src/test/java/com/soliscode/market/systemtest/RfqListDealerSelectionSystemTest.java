/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.standard.artiogen.builder.PartiesEncoder;
import com.soliscode.market.test.fix.standard.artiogen.builder.QuoteRequestEncoder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0379 (Feature 011 Rule LS-6, design "Lists", "Named dealers on a list") over the FIX wire: an RFQ
/// list names its dealers as a whole, every line the same PartyRole 35 firms in its Parties, and those
/// firms' dealers alone are invited to every line; lines that disagree refuse the list; what follows
/// from the named firms alone refuses the list, "Line k" the line as sent; a firm not on one line's
/// instrument's list refuses that line only. Every message the clients send is encoded with the
/// standard FIX 4.4 dictionary.
///
/// Profile `topology-a-rfq-dealer-selection`: Alpha (1, ARTIOCLIENT1) requests; Beta (2, ARTIOCLIENT2
/// and ARTIOCLIENT2B), Gamma (3, CODCLIENT1) and Epsilon (5, ARTIOCLIENT3) deal; Zeta (6, ARTIOREQ6)
/// may ask Beta only. SDLIST's dealers are Beta's and Epsilon's; SDMAX2 takes at most 2 firms named;
/// SDW4 is FIRST_RESPONSE.
@Tag("system")
class RfqListDealerSelectionSystemTest extends RfqListSupport {

    private static final int BETA = 2;
    private static final int GAMMA = 3;
    private static final int EPSILON = 5;
    /// How long a dealer that is not invited is watched for an invitation.
    private static final Duration QUIET = Duration.ofMillis(500);

    private static ArtioFixTestClient beta2;
    private static ArtioFixTestClient gamma;
    private static ArtioFixTestClient zeta;

    @BeforeAll
    static void startTheVenue() throws Exception {
        startVenue("topology-a", "topology-a-rfq-dealer-selection");
        logOnClients();
        beta2 = client("ARTIOCLIENT2B");
        gamma = client("CODCLIENT1");
        zeta = client("ARTIOREQ6");
    }

    @AfterAll
    static void stopTheVenue() {
        for (final ArtioFixTestClient c : new ArtioFixTestClient[] {beta2, gamma, zeta}) {
            if (c != null) {
                c.stop();
            }
        }
        stopVenue();
    }

    @BeforeEach
    void clearCaptured() {
        freshClients();
        for (final ArtioFixTestClient c : new ArtioFixTestClient[] {beta2, gamma, zeta}) {
            c.clearCaptured();
        }
    }

    @Test
    @DisplayName("a list naming two of three dealer firms invites only them to every line and they quote")
    void aListNamingTwoOfThreeDealerFirmsInvitesOnlyThemToEveryLineAndTheyQuote() {
        String quoteReqId = id("NL");
        String[] symbols = {"SDALL", "SDMAX2", "SDLIST"};
        requester.send(named(quoteReqId, symbols, BETA, EPSILON));

        String[] lineIds = new String[symbols.length];
        for (int i = 0; i < symbols.length; i++) {
            lineIds[i] = awaitLineTaken(quoteReqId, symbols[i]).getString(FixTags.QUOTE_ID);
            assertThat(awaitInvitation(dealer, symbols[i]).getString(FixTags.QUOTE_REQ_ID)).isEqualTo(lineIds[i]);
            assertThat(awaitInvitation(beta2, symbols[i]).getString(FixTags.QUOTE_REQ_ID)).isEqualTo(lineIds[i]);
            assertThat(awaitInvitation(otherDealer(), symbols[i]).getString(FixTags.QUOTE_REQ_ID))
                    .isEqualTo(lineIds[i]);
        }
        for (final String lineId : lineIds) {
            assertNone(gamma, "R", lineId, QUIET.toMillis());
        }

        // Both named firms quote; Gamma, not named, may not.
        dealer.send(lineQuote(lineIds[0], "SDALL", id("QB"), 9, 10, 100));
        otherDealer().send(lineQuote(lineIds[1], "SDMAX2", id("QE"), 19, 20, 100));
        assertThat(awaitShown(quoteReqId, "SDALL")).isNotEmpty();
        assertThat(awaitShown(quoteReqId, "SDMAX2")).isNotEmpty();
        String gammaQuote = id("QG");
        gamma.send(lineQuote(lineIds[0], "SDALL", gammaQuote, 8, 11, 100));
        FixView refused = awaitWith(gamma, "AI", FixTags.QUOTE_ID, gammaQuote);
        assertThat(refused.getString(QUOTE_STATUS)).isEqualTo("5");
        assertThat(refused.getString(FixTags.TEXT)).isEqualTo("Not invited to quote on this RFQ");
        assertEveryRfqMessageIsStandard();
    }

    @Test
    @DisplayName("lines naming different firms refuse the list as a whole")
    void linesNamingDifferentFirmsRefuseTheListAsAWhole() {
        String quoteReqId = id("ND");
        QuoteRequestEncoder request = list(quoteReqId, new Line("SDALL", '1', 100), new Line("SDMAX2", '1', 100));
        name(request, 2, 0, BETA, EPSILON);
        name(request, 2, 1, BETA);
        requester.send(request);

        FixView reject = awaitWith(requester, "AG", FixTags.QUOTE_REQ_ID, quoteReqId);
        assertThat(reject.getString(REJECT_REASON)).isEqualTo("99");
        assertThat(reject.getString(146)).as("every line").isEqualTo("2");
        assertThat(reject.getString(FixTags.TEXT)).isEqualTo("Lines 1 and 2 name different dealers");
        assertNone(requester, "AI", quoteReqId, QUIET.toMillis());
        assertEveryRfqMessageIsStandard();
    }

    @Test
    @DisplayName("a firm outside the relationships refuses the list as a whole")
    void aFirmOutsideTheRelationshipsRefusesTheListAsAWhole() {
        String quoteReqId = id("NR");
        zeta.send(named(quoteReqId, new String[] {"SDALL", "SDMAX2"}, BETA, EPSILON));

        FixView reject = awaitWith(zeta, "AG", FixTags.QUOTE_REQ_ID, quoteReqId);
        assertThat(reject.getString(REJECT_REASON)).isEqualTo("6");
        assertThat(reject.getString(146)).isEqualTo("2");
        assertThat(reject.getString(FixTags.TEXT)).isEqualTo("Line 1: Dealer firm 5 may not be asked");
        assertNone(zeta, "AI", quoteReqId, QUIET.toMillis());
    }

    @Test
    @DisplayName("a lines maximum refuses the list as a whole")
    void aLinesMaximumRefusesTheListAsAWhole() {
        String quoteReqId = id("NM");
        requester.send(named(quoteReqId, new String[] {"SDALL", "SDMAX2"}, BETA, GAMMA, EPSILON));

        FixView reject = awaitWith(requester, "AG", FixTags.QUOTE_REQ_ID, quoteReqId);
        assertThat(reject.getString(REJECT_REASON)).isEqualTo("8");
        assertThat(reject.getString(FixTags.TEXT))
                .isEqualTo("Line 2: More dealers named (3) than this instrument's maximum (2)");
        assertNone(requester, "AI", quoteReqId, QUIET.toMillis());
    }

    @Test
    @DisplayName("rule w-4 on a line refuses the list numbered as sent after a line refused alone")
    void ruleW4OnALineRefusesTheListNumberedAsSentAfterALineRefusedAlone() {
        String quoteReqId = id("NW");
        requester.send(named(quoteReqId, new String[] {"NOSUCH", "SDALL", "SDW4"}, BETA, EPSILON));

        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (all(requester, "AG", quoteReqId).size() < 2 && System.nanoTime() < deadline) {
            LockSupport.parkNanos(20_000_000L);
        }
        List<String> got = all(requester, "AG", quoteReqId).stream()
                .map(m -> m.getAll(FixTags.SYMBOL) + " " + m.getString(REJECT_REASON) + " "
                        + m.getString(FixTags.TEXT))
                .toList();
        assertThat(got).containsExactlyInAnyOrder("[NOSUCH] 1 Unknown symbol: NOSUCH",
                "[SDALL, SDW4] 99 Line 3: FIRST_RESPONSE window type requires a single-dealer RFQ");
        assertNone(requester, "AI", quoteReqId, QUIET.toMillis());
        assertEveryRfqMessageIsStandard();
    }

    @Test
    @DisplayName("a firm not on one lines instrument list refuses that line alone")
    void aFirmNotOnOneLinesInstrumentListRefusesThatLineAlone() {
        String quoteReqId = id("NU");
        requester.send(named(quoteReqId, new String[] {"SDALL", "SDLIST"}, BETA, GAMMA));

        String line = awaitLineTaken(quoteReqId, "SDALL").getString(FixTags.QUOTE_ID);
        FixView refused = awaitLine(requester, "AG", quoteReqId, "SDLIST", null);
        assertThat(refused.getString(146)).isEqualTo("1");
        assertThat(refused.getString(REJECT_REASON)).isEqualTo("6");
        assertThat(refused.getString(FixTags.TEXT)).isEqualTo("Dealer firm 3 may not be asked");
        assertThat(awaitInvitation(gamma, "SDALL").getString(FixTags.QUOTE_REQ_ID)).isEqualTo(line);
        assertThat(awaitInvitation(dealer, "SDALL").getString(FixTags.QUOTE_REQ_ID)).isEqualTo(line);
        assertNone(otherDealer(), "R", line, QUIET.toMillis());
        assertEveryRfqMessageIsStandard();
    }

    /// A list of 100 to buy on each of `symbols`, every line naming `firms`.
    private static QuoteRequestEncoder named(final String quoteReqId, final String[] symbols, final int... firms) {
        Line[] lines = new Line[symbols.length];
        for (int i = 0; i < symbols.length; i++) {
            lines[i] = new Line(symbols[i], '1', 100);
        }
        QuoteRequestEncoder request = list(quoteReqId, lines);
        for (int i = 0; i < symbols.length; i++) {
            name(request, symbols.length, i, firms);
        }
        return request;
    }

    /// Line `line` (from 0) of a list of `lines` names `firms`: Parties (453) inside its NoRelatedSym
    /// entry, PartyID (448) the firm id, PartyIDSource (447) D, PartyRole (452) 35.
    private static void name(final QuoteRequestEncoder request, final int lines, final int line,
                             final int... firms) {
        QuoteRequestEncoder.RelatedSymGroupEncoder entry = request.relatedSymGroup(lines);
        for (int i = 0; i < line; i++) {
            entry = entry.next();
        }
        PartiesEncoder.PartyIDsGroupEncoder party = entry.parties().partyIDsGroup(firms.length);
        for (int i = 0; i < firms.length; i++) {
            party.partyID(Integer.toString(firms[i])).partyIDSource('D').partyRole(35);
            if (i + 1 < firms.length) {
                party = party.next();
            }
        }
    }
}
