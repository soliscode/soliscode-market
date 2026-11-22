/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.FieldOverride;
import com.soliscode.market.api.GroupUpdate;
import com.soliscode.market.api.InstrumentGroupService;
import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.InstrumentUpdate;
import com.soliscode.market.api.Principal;
import com.soliscode.market.session.artiogen.builder.PartiesEncoder;
import com.soliscode.market.session.artiogen.builder.QuoteRequestEncoder;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/// T-0311 (RQ-11, Feature 011 design "Dealer selection"): over the FIX wire, a requester names the
/// dealer firms it asks (Parties, PartyRole 35, PartyID the firm id, PartyIDSource D) or asks all;
/// the requester's own firm is never asked; a requester firm's relationships limit whom it may ask;
/// the minimum and maximum per instrument and group are kept; Rule W-4 allows one dealer firm.
///
/// Profile `topology-a-rfq-dealer-selection`: Alpha (1, ARTIOCLIENT1) requests; Beta (2, ARTIOCLIENT2
/// and ARTIOCLIENT2B), Gamma (3, CODCLIENT1) and Epsilon (5, ARTIOCLIENT3) deal; Zeta (6, ARTIOREQ6)
/// may ask Beta only. A request names at most 3 firms; SDSEF's group needs 3.
@Tag("system")
class RfqDealerSelectionSystemTest extends RfqVenueSupport {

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
        if (gamma == null) {
            gamma = client("CODCLIENT1");
        }
        for (final ArtioFixTestClient c : new ArtioFixTestClient[] {beta2, gamma, zeta}) {
            c.clearCaptured();
        }
    }

    // --- who is invited ---

    /// An SEF-style "RFQ to 3": the request names three dealer firms, and only their sessions are
    /// invited, both of Beta's.
    @Test
    @DisplayName("an rfq to three naming three firms invites their dealers only")
    void anRfqToThreeNamingThreeFirmsInvitesTheirDealersOnly() {
        String quoteReqId = id("SEF3");
        requester.send(named(quoteReqId, "SDSEF", 2, 5, 3));
        String venueRfq = accepted(requester, quoteReqId);

        assertInvited(venueRfq, dealer, beta2, otherDealer(), gamma);
    }

    /// Naming two firms invites those two, not the third dealer firm logged on.
    @Test
    @DisplayName("a request naming firms invites those firms only")
    void aRequestNamingFirmsInvitesThoseFirmsOnly() {
        String quoteReqId = id("N2");
        requester.send(named(quoteReqId, "SDALL", 2, 5));
        String venueRfq = accepted(requester, quoteReqId);

        assertInvited(venueRfq, dealer, beta2, otherDealer());
        assertNotInvited(venueRfq, gamma);
    }

    /// Asking all invites every dealer logged on but the requester's own firm: Beta's ARTIOCLIENT2
    /// asks, and its other session, ARTIOCLIENT2B, is not invited.
    @Test
    @DisplayName("asking all invites every dealer but the requesters own firm")
    void askingAllInvitesEveryDealerButTheRequestersOwnFirm() {
        String quoteReqId = id("ALL");
        dealer.send(request(quoteReqId, "SDALL", null));
        String venueRfq = accepted(dealer, quoteReqId);

        assertInvited(venueRfq, otherDealer(), gamma);
        assertNotInvited(venueRfq, beta2);
    }

    /// Zeta may ask Beta only: asking all invites Beta's dealers alone.
    @Test
    @DisplayName("asking all under relationships invites only the related firms")
    void askingAllUnderRelationshipsInvitesOnlyTheRelatedFirms() {
        String quoteReqId = id("REL");
        zeta.send(request(quoteReqId, "SDALL", null));
        String venueRfq = accepted(zeta, quoteReqId);

        assertInvited(venueRfq, dealer, beta2);
        assertNotInvited(venueRfq, otherDealer(), gamma);
    }

    // --- refusals ---

    @Test
    @DisplayName("naming more firms than the maximum is refused 8")
    void namingMoreFirmsThanTheMaximumIsRefused8() {
        String quoteReqId = id("MAX");
        requester.send(named(quoteReqId, "SDALL", 2, 3, 5, 6));

        assertRefused(requester, quoteReqId, "8", "More dealers named (4) than this instrument's maximum (3)");
    }

    @Test
    @DisplayName("an rfq to three naming two firms is refused 8")
    void anRfqToThreeNamingTwoFirmsIsRefused8() {
        String quoteReqId = id("SEF2");
        requester.send(named(quoteReqId, "SDSEF", 2, 5));

        assertRefused(requester, quoteReqId, "8", "Fewer dealers than this instrument's minimum (3): 2 can be asked");
    }

    /// Gamma logged off: three firms named, two can be asked.
    @Test
    @DisplayName("an rfq to three with a named firm logged off is refused 8")
    void anRfqToThreeWithANamedFirmLoggedOffIsRefused8() {
        gamma.stop();
        gamma = null;
        awaitHeld("CODCLIENT1");
        String quoteReqId = id("SEFOFF");
        requester.send(named(quoteReqId, "SDSEF", 2, 5, 3));

        assertRefused(requester, quoteReqId, "8", "Fewer dealers than this instrument's minimum (3): 2 can be asked");
    }

    @Test
    @DisplayName("naming the requesters own firm is refused 6")
    void namingTheRequestersOwnFirmIsRefused6() {
        String quoteReqId = id("OWN");
        dealer.send(named(quoteReqId, "SDALL", 2, 5));

        assertRefused(dealer, quoteReqId, "6", "Dealer firm 2 may not be asked");
    }

    @Test
    @DisplayName("naming a firm not on the instruments list is refused 6")
    void namingAFirmNotOnTheInstrumentsListIsRefused6() {
        String quoteReqId = id("LIST");
        requester.send(named(quoteReqId, "SDLIST", 2, 3));

        assertRefused(requester, quoteReqId, "6", "Dealer firm 3 may not be asked");
    }

    @Test
    @DisplayName("naming a firm outside the relationships is refused 6")
    void namingAFirmOutsideTheRelationshipsIsRefused6() {
        String quoteReqId = id("NREL");
        zeta.send(named(quoteReqId, "SDALL", 2, 5));

        assertRefused(zeta, quoteReqId, "6", "Dealer firm 5 may not be asked");
    }

    @Test
    @DisplayName("a named dealer with another party id source is refused 99")
    void aNamedDealerWithAnotherPartyIdSourceIsRefused99() {
        String quoteReqId = id("SRC");
        QuoteRequestEncoder enc = request(quoteReqId, "SDALL", null);
        PartiesEncoder.PartyIDsGroupEncoder party = enc.relatedSymGroup(1).parties().partyIDsGroup(1);
        party.partyID("2").partyIDSource('C').partyRole(35);
        requester.send(enc);

        assertRefused(requester, quoteReqId, "99",
                "PartyIDSource (447) of a named dealer must be D (the venue's firm id)");
    }

    // --- runtime changes ---

    /// The group's minimum changed at runtime (Feature 033) applies to the next RFQ; one that would
    /// leave an instrument's minimum above its maximum is refused.
    @Test
    @DisplayName("a runtime change of the groups minimum applies to the next rfq")
    void aRuntimeChangeOfTheGroupsMinimumAppliesToTheNextRfq() throws Exception {
        InstrumentGroupService groups = venue.getBean(InstrumentGroupService.class);
        groups.updateGroup("SDSEFGRP", minimum(2), Principal.SYSTEM, "T-0311").get();
        try {
            String quoteReqId = id("SEFRT");
            requester.send(named(quoteReqId, "SDSEF", 2, 5));
            String venueRfq = accepted(requester, quoteReqId);
            assertInvited(venueRfq, dealer, beta2, otherDealer());

            // Refused at once or through the future, whichever the service does.
            Throwable refused = catchThrowable(
                    () -> groups.updateGroup("SDSEFGRP", minimum(4), Principal.SYSTEM, "T-0311").get());
            while (refused != null && refused.getCause() != null) {
                refused = refused.getCause();
            }
            assertThat(refused).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("min 4 is above its max 3");
        } finally {
            groups.updateGroup("SDSEFGRP", minimum(3), Principal.SYSTEM, "T-0311").get();
        }
    }

    /// An instrument's own maximum (`rfq.dealers-per-request-max`) wins over the venue's.
    @Test
    @DisplayName("an instruments own maximum is kept")
    void anInstrumentsOwnMaximumIsKept() {
        String quoteReqId = id("MAX2");
        requester.send(named(quoteReqId, "SDMAX2", 2, 3, 5));

        assertRefused(requester, quoteReqId, "8", "More dealers named (3) than this instrument's maximum (2)");
    }

    /// The instrument's maximum changed at runtime, through the instrument service the admin API's
    /// PATCH calls, applies to the next RFQ.
    @Test
    @DisplayName("a runtime change of an instruments maximum applies to the next rfq")
    void aRuntimeChangeOfAnInstrumentsMaximumAppliesToTheNextRfq() throws Exception {
        InstrumentService instruments = venue.getBean(InstrumentService.class);
        Principal operator = new Principal("op", Set.of("VENUE_OPERATOR"), "T-0311");
        instruments.updateInstrument(55, maximum(3), operator, "T-0311").get();
        try {
            String quoteReqId = id("MAX3");
            requester.send(named(quoteReqId, "SDMAX2", 2, 3, 5));
            String venueRfq = accepted(requester, quoteReqId);
            assertInvited(venueRfq, dealer, otherDealer(), gamma);
        } finally {
            instruments.updateInstrument(55, maximum(2), operator, "T-0311").get();
        }
    }

    private static InstrumentUpdate maximum(final int max) {
        return new InstrumentUpdate(null, null, null, null, null, null, null, null, null, null, null, null, null,
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.set(max));
    }

    private static GroupUpdate minimum(final int min) {
        return new GroupUpdate(null, FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.set(min), FieldOverride.keep());
    }

    // --- Rule W-4 ---

    @Test
    @DisplayName("under first response one named firm is taken and asking all is refused 99")
    void underFirstResponseOneNamedFirmIsTakenAndAskingAllIsRefused99() {
        String one = id("W4ONE");
        requester.send(named(one, "SDW4", 5));
        String venueRfq = accepted(requester, one);
        assertInvited(venueRfq, otherDealer());
        assertNotInvited(venueRfq, dealer, beta2, gamma);

        String all = id("W4ALL");
        requester.send(request(all, "SDW4", null));
        assertRefused(requester, all, "99", "FIRST_RESPONSE window type requires a single-dealer RFQ");
    }

    // --- helpers ---

    /// A request for 100 on `symbol` naming `firms` (Parties inside NoRelatedSym, PartyRole 35).
    private static QuoteRequestEncoder named(final String quoteReqId, final String symbol, final int... firms) {
        QuoteRequestEncoder enc = request(quoteReqId, symbol, null);
        PartiesEncoder.PartyIDsGroupEncoder party = enc.relatedSymGroup(1).parties().partyIDsGroup(firms.length);
        for (final int firm : firms) {
            party.partyID(Integer.toString(firm)).partyIDSource('D').partyRole(35);
            party = party.next();
        }
        return enc;
    }

    /// The RFQ's id, from the requester's QuoteStatusReport 297=0 (its QuoteID).
    private static String accepted(final ArtioFixTestClient from, final String quoteReqId) {
        return from.awaitQuoteStatus(quoteReqId, "0", TIMEOUT).getString(FixTags.QUOTE_ID);
    }

    private static void assertInvited(final String venueRfq, final ArtioFixTestClient... dealers) {
        for (final ArtioFixTestClient d : dealers) {
            awaitWith(d, "R", FixTags.QUOTE_REQ_ID, venueRfq);
        }
    }

    private static void assertNotInvited(final String venueRfq, final ArtioFixTestClient... dealers) {
        LockSupport.parkNanos(QUIET.toNanos());
        for (final ArtioFixTestClient d : dealers) {
            if (d == null) {
                continue;
            }
            List<FixView> got = d.capturedMessages();
            assertThat(got).as("no invitation to %s", venueRfq)
                    .noneMatch(m -> "R".equals(m.msgType()) && venueRfq.equals(m.getString(FixTags.QUOTE_REQ_ID)));
        }
    }

    private static void assertRefused(final ArtioFixTestClient from, final String quoteReqId, final String reason,
                                      final String text) {
        FixView reject = awaitWith(from, "AG", FixTags.QUOTE_REQ_ID, quoteReqId);
        assertThat(reject.getString(658)).isEqualTo(reason);
        assertThat(reject.getString(FixTags.TEXT)).isEqualTo(text);
    }
}
