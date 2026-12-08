/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.admin.AdminCommandRouter;
import com.soliscode.market.admin.SimpleAdminCommand;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.FieldOverride;
import com.soliscode.market.api.GroupUpdate;
import com.soliscode.market.api.InstrumentGroupService;
import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.RfqWindowType;
import com.soliscode.market.api.SessionUpdate;
import com.soliscode.market.session.ArtioMarketAcceptor;
import com.soliscode.market.session.RfqLogonGate;
import com.soliscode.market.test.ArtioVenueSessions;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.ResumingOrderEntryClient;
import com.soliscode.market.test.fix.builder.ArtioQuoteCancelBuilder;
import com.soliscode.market.test.fix.builder.ArtioQuoteResponseBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0303 (RQ-3) over the FIX wire: the RFQ lifecycle as api-contracts "RFQ over FIX 4.4" gives it,
/// on a venue of its own with short timers (profile `topology-a-rfq-lifecycle`: quoting closes after
/// 2 s, the requester has 2 s to accept, an ExpireTime is capped at 4 s).
///
/// ARTIOCLIENT1 requests; ARTIOCLIENT2 and ARTIOCLIENT3 are the dealers of every instrument here.
/// Times sent to the venue are on its own clock, which the tests read.
@Tag("system")
class RfqLifecycleSystemTest extends RfqVenueSupport {

    @BeforeAll
    static void startTheVenue() throws Exception {
        startVenue("topology-a", "topology-a-rfq-lifecycle");
        // Rule W-3: the requester closes RFQW3's window; the 4 s cap is its safety bound.
        venue.getBean(InstrumentGroupService.class).updateGroup("RFQW3GRP", new GroupUpdate(
                null, FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.set(RfqWindowType.REQUESTER_CLOSE),
                FieldOverride.keep()), Principal.SYSTEM, "T-0303 W-3").get();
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

    // --- dealer pass and eager expiry ---

    @Test
    @DisplayName("when every dealer passes the rfq ends at once")
    void whenEveryDealerPassesTheRfqEndsAtOnce() {
        String quoteReqId = id("PASS");
        String venueRfq = open(quoteReqId, "RFQPASS", null);
        venueRfq(otherDealer(), "RFQPASS");

        dealer.send(pass(venueRfq, "RFQPASS"));
        otherDealer().send(pass(venueRfq, "RFQPASS"));

        FixView ended = requester.awaitQuoteStatus(quoteReqId, "7", TIMEOUT);
        assertThat(ended.getString(FixTags.TEXT)).isEqualTo("No quotes");
    }

    // --- revision and withdrawal ---

    @Test
    @DisplayName("a revision replaces the quote the requester was shown")
    void aRevisionReplacesTheQuoteTheRequesterWasShown() {
        String quoteReqId = id("REV");
        String venueRfq = open(quoteReqId, "RFQLIVE", null);
        dealer.send(quote(venueRfq, "RFQLIVE", id("A"), "12", null));
        String first = requester.awaitPresentedQuoteId(quoteReqId, "12", TIMEOUT);

        dealer.send(quote(venueRfq, "RFQLIVE", id("B"), "11", null));

        String second = requester.awaitPresentedQuoteId(quoteReqId, "11", TIMEOUT);
        assertThat(second).isNotEqualTo(first);
        FixView removed = awaitWith(requester, "AI", FixTags.QUOTE_ID, first);
        assertThat(removed.getString(297)).as("Removed from Market").isEqualTo("6");
    }

    @Test
    @DisplayName("a dealer withdraws one quote and both sides are told")
    void aDealerWithdrawsOneQuoteAndBothSidesAreTold() {
        String quoteReqId = id("WD");
        String venueRfq = open(quoteReqId, "RFQLIVE", null);
        String own = id("W");
        dealer.send(quote(venueRfq, "RFQLIVE", own, "12", null));
        String shown = requester.awaitPresentedQuoteId(quoteReqId, "12", TIMEOUT);

        dealer.send(ArtioQuoteCancelBuilder.create().quoteReqId(venueRfq).quoteId(own).quoteCancelType(1).build());

        assertThat(awaitWith(dealer, "AI", 297, "1").getString(FixTags.QUOTE_ID)).isEqualTo(own);
        assertThat(awaitWith(requester, "AI", FixTags.QUOTE_ID, shown).getString(297)).isEqualTo("6");
    }

    // --- ValidUntilTime and ExpireTime ---

    @Test
    @DisplayName("a quote past its valid until time expires and cannot be accepted")
    void aQuotePastItsValidUntilTimeExpiresAndCannotBeAccepted() {
        String quoteReqId = id("VUT");
        String venueRfq = open(quoteReqId, "RFQLIVE", null);
        String own = id("V");
        dealer.send(quote(venueRfq, "RFQLIVE", own, "12", utc(venueNow() + 700)));
        String shown = requester.awaitPresentedQuoteId(quoteReqId, "12", TIMEOUT);

        FixView expired = awaitWith(requester, "AI", FixTags.QUOTE_ID, shown);
        assertThat(expired.getString(297)).as("Expired").isEqualTo("7");
        awaitQuoteStatusOf(dealer, own, "7");

        String respId = id("HIT");
        requester.send(ArtioQuoteResponseBuilder.create().quoteRespId(respId).quoteReqId(quoteReqId)
                .quoteId(shown).quoteRespType(1).build());
        FixView refused = awaitWith(requester, "8", FixTags.CL_ORD_ID, respId);
        assertThat(refused.getString(FixTags.EXEC_TYPE)).isEqualTo("8");
        assertThat(refused.getString(40)).isEqualTo("D");
        assertThat(refused.getString(FixTags.TEXT)).startsWith("Quote no longer active");
    }

    @Test
    @DisplayName("the requests expire time closes quoting and is capped at four seconds")
    void theRequestsExpireTimeClosesQuotingAndIsCappedAtFourSeconds() {
        String early = id("EXP");
        String expireTime = utc(venueNow() + 800);
        requester.send(request(early, "RFQPASS", expireTime));
        FixView ack = requester.awaitQuoteStatus(early, "0", TIMEOUT);
        assertThat(ack.getString(126)).as("the requested close").isEqualTo(expireTime);
        assertThat(requester.awaitQuoteStatus(early, "7", TIMEOUT).getString(FixTags.TEXT))
                .isEqualTo("No tradeable quotes received");

        String late = id("CAP");
        long sent = venueNow();
        requester.send(request(late, "RFQPASS", utc(sent + 60_000)));
        long close = Instant.from(UTC.parse(requester.awaitQuoteStatus(late, "0", TIMEOUT).getString(126)))
                .toEpochMilli();
        assertThat(close).as("max-timer-seconds 4").isBetween(sent + 3_000, sent + 5_000);
    }

    @Test
    @DisplayName("an expire time already past is refused")
    void anExpireTimeAlreadyPastIsRefused() {
        String quoteReqId = id("PAST");
        requester.send(request(quoteReqId, "RFQPASS", utc(venueNow() - 1_000)));

        FixView refused = awaitWith(requester, "AG", FixTags.QUOTE_REQ_ID, quoteReqId);
        assertThat(refused.getString(658)).as("Too Late to Enter").isEqualTo("4");
    }

    // --- selection timeout, SEALED, W-3 ---

    @Test
    @DisplayName("the selection timeout ends an rfq the requester left alone")
    void theSelectionTimeoutEndsAnRfqTheRequesterLeftAlone() {
        String quoteReqId = id("SEL");
        String venueRfq = open(quoteReqId, "RFQLIVE", null);
        String own = id("S");
        dealer.send(quote(venueRfq, "RFQLIVE", own, "12", null));

        FixView ended = requester.awaitQuoteStatus(quoteReqId, "7", TIMEOUT);
        assertThat(ended.getString(FixTags.TEXT)).isEqualTo("Selection timeout expired");
        // T-0351: a QuoteResponse names the dealer's quote by its own QuoteID (FIX 4.4 has no 131 on it).
        FixView told = awaitWith(dealer, "AJ", FixTags.QUOTE_ID, own);
        assertThat(told.getString(694)).as("Expired").isEqualTo("3");
    }

    @Test
    @DisplayName("under sealed quotes are shown when quoting closes")
    void underSealedQuotesAreShownWhenQuotingCloses() {
        String quoteReqId = id("SEAL");
        String venueRfq = open(quoteReqId, "RFQSEAL", null);
        long sent = System.nanoTime();
        dealer.send(quote(venueRfq, "RFQSEAL", id("Z"), "12", null));
        awaitWith(dealer, "AI", 297, "0");

        LockSupport.parkNanos(Duration.ofMillis(800).toNanos());
        assertThat(requester.capturedMessages()).as("nothing shown before quoting closes")
                .noneMatch(m -> "S".equals(m.msgType()));

        String shown = requester.awaitPresentedQuoteId(quoteReqId, "12", TIMEOUT);
        assertThat(System.nanoTime() - sent).as("shown at the close").isGreaterThan(Duration.ofMillis(1_500).toNanos());
        hitAndAwaitFill(quoteReqId, shown);
    }

    @Test
    @DisplayName("under W3 quoting stays open past the timer until the requester accepts")
    void underW3QuotingStaysOpenPastTheTimerUntilTheRequesterAccepts() {
        String quoteReqId = id("W3");
        String venueRfq = open(quoteReqId, "RFQW3", null);
        venueRfq(otherDealer(), "RFQW3");
        dealer.send(quote(venueRfq, "RFQW3", id("F"), "12", null));
        LockSupport.parkNanos(Duration.ofMillis(2_300).toNanos());

        otherDealer().send(quote(venueRfq, "RFQW3", id("G"), "11", null));
        assertThat(awaitWith(otherDealer(), "AI", FixTags.QUOTE_REQ_ID, venueRfq).getString(297))
                .as("still quoting after the 2 s timer").isEqualTo("0");

        hitAndAwaitFill(quoteReqId, requester.awaitPresentedQuoteId(quoteReqId, "11", TIMEOUT));
    }

    // --- disconnects and the instrument's halt ---

    @Test
    @DisplayName("the requesters disconnect ends its rfq and the dealers are told")
    void theRequestersDisconnectEndsItsRfqAndTheDealersAreTold() {
        ArtioFixTestClient leaving = client("CODCLIENT1");
        try {
            String quoteReqId = id("DC1");
            leaving.send(request(quoteReqId, "RFQLIVE", null));
            String venueRfq = venueRfq(dealer, "RFQLIVE");

            leaving.stop();

            // T-0351: a dealer that had not quoted is told by QuoteStatusReport, the RFQ's id its QuoteID.
            FixView told = awaitWith(dealer, "AI", FixTags.QUOTE_REQ_ID, venueRfq);
            assertThat(told.getString(297)).as("Removed from Market").isEqualTo("6");
            assertThat(told.getString(FixTags.QUOTE_ID)).isEqualTo(venueRfq);
            assertThat(told.getString(FixTags.TEXT)).isEqualTo("Requester disconnected");
        } finally {
            leaving.stop();
        }
    }

    @Test
    @DisplayName("a dealers disconnect withdraws its quote and it logs on again")
    void aDealersDisconnectWithdrawsItsQuoteAndItLogsOnAgain() {
        String quoteReqId = id("DC2");
        String venueRfq = open(quoteReqId, "RFQLIVE", null);
        otherDealer().send(quote(venueRfq, "RFQLIVE", id("D"), "12", null));
        String shown = requester.awaitPresentedQuoteId(quoteReqId, "12", TIMEOUT);

        otherDealer().stop();
        otherDealer = null;

        FixView removed = awaitWith(requester, "AI", FixTags.QUOTE_ID, shown);
        assertThat(removed.getString(297)).as("Removed from Market").isEqualTo("6");
        assertThat(removed.getString(FixTags.TEXT)).isEqualTo("Quote withdrawn: the dealer disconnected");
        otherDealer = client("ARTIOCLIENT3");
    }

    /// Rule DC-2 with `rfqCancelOnDisconnect` off (set as the admin API sets it): the dealer's quote
    /// stays live while it is away and can be hit; its fill waits in its session held offline and
    /// reaches it when it logs on again (api-contracts, 10).
    @Test
    @DisplayName("a dealer away with cancel on disconnect off keeps its quote and gets its fill on return")
    void aDealerAwayWithCancelOnDisconnectOffKeepsItsQuoteAndGetsItsFillOnReturn() throws Exception {
        MembershipService membership = venue.getBean(MembershipService.class);
        membership.updateSession(VENUE, "ARTIOCLIENT3", new SessionUpdate(null, null, null, false),
                Principal.SYSTEM, "T-0303 rfq-cancel-on-disconnect off").get();
        otherDealer().stop();
        otherDealer = null;
        // #374: stop() returns before the venue has dropped the connection, and Artio refuses a Logon
        // for a session still logged on (closing the new connection without a reply). The session is
        // held offline once the venue has handled the disconnect.
        awaitHeld("ARTIOCLIENT3");
        ResumingOrderEntryClient away = new ResumingOrderEntryClient("ARTIOCLIENT3", VENUE);
        try {
            assertThat(away.connect("localhost", oePort, true, TIMEOUT)).as("the dealer's logon").isTrue();
            ArtioVenueSessions.awaitAcquired(venue, VENUE, "ARTIOCLIENT3", TIMEOUT);
            String quoteReqId = id("AWAY");
            String venueRfq = open(quoteReqId, "RFQLIVE", null);
            String own = id("K");
            away.send(quote(venueRfq, "RFQLIVE", own, "12", null));
            String shown = requester.awaitPresentedQuoteId(quoteReqId, "12", TIMEOUT);

            away.logout();
            awaitHeld("ARTIOCLIENT3");
            assertThat(requester.capturedMessages()).as("the quote stays live")
                    .noneMatch(m -> "AI".equals(m.msgType()) && m.isSetField(FixTags.QUOTE_ID)
                            && shown.equals(m.getString(FixTags.QUOTE_ID)));
            hitAndAwaitFill(quoteReqId, shown);

            assertThat(away.reconnect("localhost", oePort, TIMEOUT)).as("the dealer logs on again").isTrue();
            ResumingOrderEntryClient.Report fill = away.awaitReport(own, 'F', TIMEOUT);
            assertThat(fill).as("the fill kept for it while it was away").isNotNull();
            assertThat(fill.possDup()).as("fetched by its resend request").isTrue();
        } finally {
            away.close();
            membership.updateSession(VENUE, "ARTIOCLIENT3", new SessionUpdate(null, null, null, true),
                    Principal.SYSTEM, "T-0303 restore").get();
        }
    }

    /// T-0353: with `rfqCancelOnDisconnect` off a dealer's quotes survive its reconnect, and their
    /// QuoteIDs stay the dealer's on its new logon (a new session): reusing one is refused (297=5)
    /// and leaves the quote as it was; a QuoteStatusRequest and a QuoteCancel name the quotes by them;
    /// and the fill of one reaches the dealer's new session under its QuoteID. RFQW3's quoting stays
    /// open until the requester accepts (4 s at most), so the quotes are live throughout.
    @Test
    @DisplayName("a dealers quote ids stays its own across a reconnect")
    void aDealersQuoteIdsStaysItsOwnAcrossAReconnect() throws Exception {
        MembershipService membership = venue.getBean(MembershipService.class);
        membership.updateSession(VENUE, "ARTIOCLIENT3", new SessionUpdate(null, null, null, false),
                Principal.SYSTEM, "T-0353 rfq-cancel-on-disconnect off").get();
        try {
            String hitReqId = id("RC-H");
            String hitRfq = open(hitReqId, "RFQW3", null);
            String kept = id("RC-K");
            assertThat(venueRfq(otherDealer(), "RFQW3")).as("ARTIOCLIENT3 is invited").isEqualTo(hitRfq);
            otherDealer().send(quote(hitRfq, "RFQW3", kept, "12", null));
            String shownKept = requester.awaitPresentedQuoteId(hitReqId, "12", TIMEOUT);

            String cancelReqId = id("RC-C");
            String cancelRfq = open(cancelReqId, "RFQW3", null);
            String withdrawn = id("RC-W");
            otherDealer().send(quote(cancelRfq, "RFQW3", withdrawn, "13", null));
            String shownWithdrawn = requester.awaitPresentedQuoteId(cancelReqId, "13", TIMEOUT);

            otherDealer().stop();
            otherDealer = null;
            awaitHeld("ARTIOCLIENT3");
            ArtioFixTestClient back = client("ARTIOCLIENT3");
            otherDealer = back;

            back.send(quote(hitRfq, "RFQW3", kept, "11", null));
            FixView reused = awaitQuoteStatusOf(back, kept, "5");
            assertThat(reused.getString(FixTags.TEXT)).isEqualTo("QuoteID " + kept + " has already been used");

            String statusReqId = id("RC-S");
            back.send(statusRequest(statusReqId, "RFQW3", kept));
            FixView status = awaitWith(back, "AI", 649, statusReqId);
            assertThat(status.getString(FixTags.QUOTE_ID)).isEqualTo(kept);
            assertThat(status.getString(297)).as("the surviving quote, still live").isEqualTo("0");
            assertThat(status.getString(FixTags.QUOTE_REQ_ID)).isEqualTo(hitRfq);

            back.send(ArtioQuoteCancelBuilder.create().quoteReqId(cancelRfq).quoteId(withdrawn)
                    .quoteCancelType(1).build());
            awaitQuoteStatusOf(back, withdrawn, "1");
            awaitQuoteStatusOf(requester, shownWithdrawn, "6");

            hitAndAwaitFill(hitReqId, shownKept);
            FixView fill = awaitWith(back, "8", FixTags.CL_ORD_ID, kept);
            assertThat(fill.getString(FixTags.EXEC_TYPE)).isEqualTo("F");
            assertThat(new BigDecimal(fill.getString(31))).as("the surviving quote's price, not the reuse's")
                    .isEqualByComparingTo("12");
            assertThat(requester.capturedMessages()).as("the reuse was never shown")
                    .noneMatch(m -> "S".equals(m.msgType()) && hitReqId.equals(m.getString(FixTags.QUOTE_REQ_ID))
                            && m.isSetField(133)
                            && new BigDecimal(m.getString(133)).compareTo(new BigDecimal("11")) == 0);
        } finally {
            membership.updateSession(VENUE, "ARTIOCLIENT3", new SessionUpdate(null, null, null, true),
                    Principal.SYSTEM, "T-0353 restore").get();
        }
    }

    @Test
    @DisplayName("a halt ends the instruments rfqs and none opens while halted")
    void aHaltEndsTheInstrumentsRfqsAndNoneOpensWhileHalted() {
        String quoteReqId = id("HALT");
        String venueRfq = open(quoteReqId, "RFQHALT", null);
        AdminCommandRouter admin = venue.getBean(AdminCommandRouter.class);
        admin.route(new SimpleAdminCommand().withCommandType(AdminCommandType.HALT_INSTRUMENT.wireValue())
                .withInstrumentId(34).withCorrelationId(1L), "test-operator");
        try {
            FixView ended = requester.awaitQuoteStatus(quoteReqId, "6", TIMEOUT);
            assertThat(ended.getString(FixTags.TEXT)).isEqualTo("Instrument halted");
            assertThat(awaitWith(dealer, "AI", FixTags.QUOTE_REQ_ID, venueRfq).getString(297)).isEqualTo("6");

            String whileHalted = id("HALTED");
            requester.send(request(whileHalted, "RFQHALT", null));
            assertThat(awaitWith(requester, "AG", FixTags.QUOTE_REQ_ID, whileHalted).getString(658))
                    .as("Exchange Closed").isEqualTo("2");
        } finally {
            admin.route(new SimpleAdminCommand().withCommandType(AdminCommandType.RESUME_INSTRUMENT.wireValue())
                    .withInstrumentId(34).withCorrelationId(2L), "test-operator");
        }
        // Once the instrument trades again, RFQs open on it again.
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        boolean reopened = false;
        while (!reopened && System.nanoTime() < deadline) {
            String again = id("RESUMED");
            requester.send(request(again, "RFQHALT", null));
            FixView answer = awaitEither(requester, again);
            reopened = "AI".equals(answer.msgType()) && "0".equals(answer.getString(297));
            if (!reopened) {
                LockSupport.parkNanos(50_000_000L);
            }
        }
        assertThat(reopened).as("an RFQ opens on RFQHALT after the resume").isTrue();
    }

    /// Rule DC-3: while a dealer's quotes are being withdrawn its logon is refused; once they are, it
    /// logs on.
    @Test
    @DisplayName("a dealers logon is refused while the logon gate is shut")
    void aDealersLogonIsRefusedWhileTheLogonGateIsShut() {
        RfqLogonGate gate = venue.getBean(RfqLogonGate.class);
        ArtioMarketAcceptor acceptor = venue.getBean("artioMarketAcceptor", ArtioMarketAcceptor.class);
        String dealerId = "ARTIOCLIENT3"; // ADR 065: the gate is keyed by the dealer's CompID
        otherDealer().stop();
        otherDealer = null;
        // The venue handles the dealer's own disconnect first: its withdrawal opens the gate again.
        long settled = System.nanoTime() + TIMEOUT.toNanos();
        while (acceptor.isSessionRegistered(VENUE, "ARTIOCLIENT3") || gate.isPending(dealerId)) {
            assertThat(System.nanoTime()).as("the dealer's disconnect is handled").isLessThan(settled);
            LockSupport.parkNanos(10_000_000L);
        }
        gate.withdrawing(dealerId);
        ResumingOrderEntryClient refused = new ResumingOrderEntryClient("ARTIOCLIENT3", VENUE);
        try {
            refused.connect("localhost", oePort, true, Duration.ofSeconds(2));
            LockSupport.parkNanos(Duration.ofMillis(500).toNanos());
            assertThat(acceptor.isSessionRegistered(VENUE, "ARTIOCLIENT3")).as("refused at logon").isFalse();
        } finally {
            refused.close();
            gate.withdrawn(dealerId);
        }
        otherDealer = client("ARTIOCLIENT3");
    }

    @Test
    @DisplayName("a status request reports the live quotes as each session knows them")
    void aStatusRequestReportsTheLiveQuotesAsEachSessionKnowsThem() {
        String quoteReqId = id("QSR");
        String venueRfq = open(quoteReqId, "RFQLIVE", null);
        String own = id("Q");
        dealer.send(quote(venueRfq, "RFQLIVE", own, "12", null));
        String shown = requester.awaitPresentedQuoteId(quoteReqId, "12", TIMEOUT);

        requester.send(statusRequest("SR-R-" + id(""), "RFQLIVE", shown));
        FixView toRequester = awaitWith(requester, "AI", FixTags.QUOTE_ID, shown);
        assertThat(toRequester.getString(649)).startsWith("SR-R-");
        assertThat(toRequester.getString(297)).isEqualTo("0");
        assertThat(toRequester.getString(FixTags.QUOTE_REQ_ID)).isEqualTo(quoteReqId);

        dealer.send(statusRequest("SR-D-" + id(""), "RFQLIVE", own));
        FixView toDealer = awaitWith(dealer, "AI", 649, null);
        assertThat(toDealer.getString(FixTags.QUOTE_ID)).isEqualTo(own);
        assertThat(toDealer.getString(FixTags.QUOTE_REQ_ID)).isEqualTo(venueRfq);

        // An instrument no test of this class opens an RFQ on: the halt test leaves one open on
        // RFQHALT once it has resumed, so asking there depended on the order the tests ran in (#374).
        String none = "SR-N-" + id("");
        requester.send(statusRequest(none, "RFQNODLR", ""));
        assertThat(awaitWith(requester, "AI", 649, none).getString(297)).as("Quote Not Found").isEqualTo("9");
    }

}
