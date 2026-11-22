/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.NewAccountRequest;
import com.soliscode.market.api.NotionalBasis;
import com.soliscode.market.api.PriceBasis;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.RfqRiskCheck;
import com.soliscode.market.refdata.InMemoryMembershipService;
import com.soliscode.market.session.KillSwitchRegistry;
import com.soliscode.market.session.artiogen.builder.QuoteEncoder;
import com.soliscode.market.session.artiogen.builder.QuoteRequestEncoder;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioQuoteRequestBuilder;
import com.soliscode.market.test.fix.builder.ArtioQuoteResponseBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0308 (Feature 011 Rule RK, RQ-8) over the FIX wire: both sides of an RFQ trade meet their limits,
/// on the instrument's notional basis, and a killed or suspended firm can neither request, quote nor
/// accept. A venue of its own (profiles `topology-a-rfq-lifecycle` and `topology-a-rfq-risk`):
/// ARTIOCLIENT1 (Firm Alpha, 1) requests; ARTIOCLIENT2 (Firm Beta, 2) and ARTIOCLIENT3 (Firm Epsilon,
/// 5) quote. The requester's account RISKREQ may trade a notional of 100 at 45 per unit; the dealer's
/// RISKDLR may be short 50 at most.
@Tag("system")
class RfqRiskSystemTest extends RfqVenueSupport {

    private static final String RISK = "RFQRISK";
    private static final String BOND = "RFQBOND";
    private static final int ALPHA = 1;
    private static final int BETA = 2;
    private static final long QTY = 100L;

    @BeforeAll
    static void startTheVenue() throws Exception {
        startVenue("topology-a", "topology-a-rfq-lifecycle", "topology-a-rfq-risk");
        InMemoryMembershipService membership = venue.getBean(InMemoryMembershipService.class);
        long maxNotional = NotionalBasis.DEFAULT.notional(QTY, PriceScale.parse("45"));
        membership.createAccount(new NewAccountRequest(4101, ALPHA, "RISKREQ", maxNotional, 0, 0, 0, 0, 0, 0),
                Principal.SYSTEM, "T-0308 test setup").get();
        membership.createAccount(new NewAccountRequest(4102, BETA, "RISKDLR", 0, 0, 0, 50, 0, 0, 0),
                Principal.SYSTEM, "T-0308 test setup").get();
        logOnClients();
    }

    @AfterAll
    static void stopTheVenue() {
        stopVenue();
    }

    @BeforeEach
    void fresh() {
        freshClients();
    }

    @AfterEach
    void liftEveryBlock() throws Exception {
        venue.getBean(KillSwitchRegistry.class).clearAll();
        InMemoryMembershipService membership = venue.getBean(InMemoryMembershipService.class);
        for (final int firm : new int[] {ALPHA, BETA}) {
            if (membership.findFirm(firm).orElseThrow().suspended()) {
                membership.resumeFirm(firm, Principal.SYSTEM, "T-0308 test teardown").get();
            }
        }
    }

    // ------------------------------------------------------------------ limits (RK-1, RK-3, RK-4)

    @Test
    @DisplayName("an acceptance over the requesters notional is refused 3 nothing trades and a cheaper quote is then "
            + "accepted")
    void anAcceptanceOverTheRequestersNotionalIsRefused3NothingTradesAndACheaperQuoteIsThenAccepted() {
        String quoteReqId = id("REQ");
        String rfq = openRfq(quoteReqId, RISK, "RISKREQ");
        String dear = id("Q");
        String cheap = id("Q");
        dealer.send(quote(rfq, RISK, dear, "50", null));
        otherDealer().send(quote(rfq, RISK, cheap, "40", null));

        FixView refused = accept(quoteReqId, requester.awaitPresentedQuoteId(quoteReqId, "50", TIMEOUT));
        assertThat(refused.getString(FixTags.EXEC_TYPE)).isEqualTo("8");
        assertThat(refused.getString(103)).isEqualTo("3");
        assertThat(refused.getString(58)).isEqualTo("Order notional exceeds maximum");
        assertNoFill(dealer);

        FixView filled = accept(quoteReqId, requester.awaitPresentedQuoteId(quoteReqId, "40", TIMEOUT));
        assertThat(filled.getString(FixTags.EXEC_TYPE)).isEqualTo("F");
    }

    @Test
    @DisplayName("an acceptance over the dealers position is refused 3 with the dealers text and its quote stays live")
    void anAcceptanceOverTheDealersPositionIsRefused3WithTheDealersTextAndItsQuoteStaysLive() {
        String quoteReqId = id("REQ");
        String rfq = openRfq(quoteReqId, RISK, null);
        String limited = id("Q");
        QuoteEncoder q = quote(rfq, RISK, limited, "40", null);
        q.account("RISKDLR");
        dealer.send(q);
        otherDealer().send(quote(rfq, RISK, id("Q"), "41", null));

        String shownLimited = requester.awaitPresentedQuoteId(quoteReqId, "40", TIMEOUT);
        FixView refused = accept(quoteReqId, shownLimited);
        assertThat(refused.getString(FixTags.EXEC_TYPE)).isEqualTo("8");
        assertThat(refused.getString(103)).isEqualTo("3");
        assertThat(refused.getString(58)).isEqualTo(RfqRiskCheck.DEALER_LIMIT_TEXT);
        assertNoFill(dealer);
        // KEEP_QUOTE (the default): the dealer is told nothing, and its quote is not withdrawn.
        assertThat(dealer.capturedMessages()).noneMatch(m -> "AI".equals(m.msgType()) && m.isSetField(297)
                && "6".equals(m.getString(297)));

        FixView filled = accept(quoteReqId, requester.awaitPresentedQuoteId(quoteReqId, "41", TIMEOUT));
        assertThat(filled.getString(FixTags.EXEC_TYPE)).isEqualTo("F");
    }

    @Test
    @DisplayName("the notional follows the instruments basis and multiplier")
    void theNotionalFollowsTheInstrumentsBasisAndMultiplier() {
        // 100 at 50 as a percent of par, × 10: a tenth of 100 at 50 per unit, within RISKREQ's limit.
        assertThat(new NotionalBasis(PriceBasis.PERCENT_OF_PAR, 10L).notional(QTY, PriceScale.parse("50")))
                .isLessThan(NotionalBasis.DEFAULT.notional(QTY, PriceScale.parse("45")));
        String passing = id("REQ");
        String rfq = openRfq(passing, BOND, "RISKREQ");
        dealer.send(quote(rfq, BOND, id("Q"), "50", null));
        assertThat(accept(passing, requester.awaitPresentedQuoteId(passing, "50", TIMEOUT))
                .getString(FixTags.EXEC_TYPE)).isEqualTo("F");

        // 100 at 500 on the bond is the notional of 100 at 50 per unit: over it.
        String refusing = id("REQ");
        String rfq2 = openRfq(refusing, BOND, "RISKREQ");
        dealer.send(quote(rfq2, BOND, id("Q"), "500", null));
        FixView refused = accept(refusing, requester.awaitPresentedQuoteId(refusing, "500", TIMEOUT));
        assertThat(refused.getString(103)).isEqualTo("3");
        assertThat(refused.getString(58)).isEqualTo("Order notional exceeds maximum");
    }

    // ------------------------------------------------------------------ kill switch and suspension (RK-2)

    @Test
    @DisplayName("a killed firm can neither request quote nor accept")
    void aKilledFirmCanNeitherRequestQuoteNorAccept() throws Exception {
        KillSwitchRegistry killSwitch = venue.getBean(KillSwitchRegistry.class);

        // Request: Firm Alpha killed.
        killSwitch.blockFirm(ALPHA);
        String refusedRequest = id("REQ");
        requester.send(request(refusedRequest, RISK, null));
        FixView ag = awaitEither(requester, refusedRequest);
        assertThat(ag.msgType()).isEqualTo("AG");
        assertThat(ag.getString(658)).isEqualTo("6");
        assertThat(ag.getString(58)).isEqualTo("Kill switch active");
        killSwitch.unblockFirm(ALPHA);

        // Quote: Firm Beta killed.
        String quoteReqId = id("REQ");
        String rfq = openRfq(quoteReqId, RISK, null);
        killSwitch.blockFirm(BETA);
        String refusedQuote = id("Q");
        dealer.send(quote(rfq, RISK, refusedQuote, "40", null));
        assertThat(awaitQuoteStatusOf(dealer, refusedQuote, "5").getString(58)).isEqualTo("Kill switch active");
        killSwitch.unblockFirm(BETA);

        // Accept: Firm Alpha killed after it was shown a quote.
        otherDealer().send(quote(rfq, RISK, id("Q"), "41", null));
        String shown = requester.awaitPresentedQuoteId(quoteReqId, "41", TIMEOUT);
        killSwitch.blockFirm(ALPHA);
        FixView refused = accept(quoteReqId, shown);
        assertThat(refused.getString(FixTags.EXEC_TYPE)).isEqualTo("8");
        assertThat(refused.getString(103)).isEqualTo("2");
        assertThat(refused.getString(58)).isEqualTo("Kill switch active");
        assertNoFill(otherDealer());
    }

    @Test
    @DisplayName("a suspended firm can neither request quote nor accept")
    void aSuspendedFirmCanNeitherRequestQuoteNorAccept() throws Exception {
        InMemoryMembershipService membership = venue.getBean(InMemoryMembershipService.class);

        membership.suspendFirm(ALPHA, Principal.SYSTEM, "T-0308").get();
        String refusedRequest = id("REQ");
        requester.send(request(refusedRequest, RISK, null));
        FixView ag = awaitEither(requester, refusedRequest);
        assertThat(ag.getString(658)).isEqualTo("6");
        assertThat(ag.getString(58)).isEqualTo("Firm suspended");
        membership.resumeFirm(ALPHA, Principal.SYSTEM, "T-0308").get();

        String quoteReqId = id("REQ");
        String rfq = openRfq(quoteReqId, RISK, null);
        membership.suspendFirm(BETA, Principal.SYSTEM, "T-0308").get();
        String refusedQuote = id("Q");
        dealer.send(quote(rfq, RISK, refusedQuote, "40", null));
        assertThat(awaitQuoteStatusOf(dealer, refusedQuote, "5").getString(58)).isEqualTo("Firm suspended");
        membership.resumeFirm(BETA, Principal.SYSTEM, "T-0308").get();

        otherDealer().send(quote(rfq, RISK, id("Q"), "41", null));
        String shown = requester.awaitPresentedQuoteId(quoteReqId, "41", TIMEOUT);
        membership.suspendFirm(ALPHA, Principal.SYSTEM, "T-0308").get();
        FixView refused = accept(quoteReqId, shown);
        assertThat(refused.getString(103)).isEqualTo("2");
        assertThat(refused.getString(58)).isEqualTo("Firm suspended");
    }

    // ------------------------------------------------------------------ a dealer killed after quoting (RK-5, RK-6)

    @Test
    @DisplayName("a dealer firm killed after quoting is refused 0 and its quotes on both rfqs are withdrawn")
    void aDealerFirmKilledAfterQuotingIsRefused0AndItsQuotesOnBothRfqsAreWithdrawn() {
        String first = id("REQ");
        String rfq1 = openRfq(first, RISK, null);
        String second = id("REQ");
        String rfq2 = openRfq(second, BOND, null);
        String q1 = id("Q");
        String q2 = id("Q");
        dealer.send(quote(rfq1, RISK, q1, "40", null));
        dealer.send(quote(rfq2, BOND, q2, "40", null));
        otherDealer().send(quote(rfq2, BOND, id("Q"), "41", null));
        String shown = requester.awaitPresentedQuoteId(first, "40", TIMEOUT);
        requester.awaitPresentedQuoteId(second, "41", TIMEOUT);

        venue.getBean(KillSwitchRegistry.class).blockFirm(BETA);
        FixView refused = accept(first, shown);

        assertThat(refused.getString(FixTags.EXEC_TYPE)).isEqualTo("8");
        assertThat(refused.getString(103)).isEqualTo("0");
        assertThat(refused.getString(58)).isEqualTo(RfqRiskCheck.DEALER_BLOCKED_TEXT);
        assertThat(awaitQuoteStatusOf(dealer, q1, "6").getString(58)).isEqualTo("Withdrawn by the venue");
        assertThat(awaitQuoteStatusOf(dealer, q2, "6").getString(58)).isEqualTo("Withdrawn by the venue");
        assertNoFill(dealer);
        // The second RFQ goes on with the other dealer's quote.
        assertThat(accept(second, requester.awaitPresentedQuoteId(second, "41", TIMEOUT))
                .getString(FixTags.EXEC_TYPE)).isEqualTo("F");
    }

    // ------------------------------------------------------------------ helpers

    private static String openRfq(final String quoteReqId, final String symbol, final @Nullable String account) {
        QuoteRequestEncoder enc = ArtioQuoteRequestBuilder.create().quoteReqId(quoteReqId).symbol(symbol)
                .side('1').orderQty(QTY).build();
        if (account != null) {
            enc.relatedSymGroup(1).account(account);
        }
        requester.send(enc);
        requester.awaitQuoteStatus(quoteReqId, "0", TIMEOUT);
        return venueRfq(dealer, symbol);
    }

    /// Accepts a quote shown and returns the ExecutionReport that answers it.
    private static FixView accept(final String quoteReqId, final String venueQuote) {
        String respId = id("HIT");
        requester.send(ArtioQuoteResponseBuilder.create().quoteRespId(respId).quoteReqId(quoteReqId)
                .quoteId(venueQuote).quoteRespType(1).build());
        return awaitWith(requester, "8", FixTags.CL_ORD_ID, respId);
    }

    /// No fill reaches the dealer (given time to arrive, had there been one).
    private static void assertNoFill(final ArtioFixTestClient c) {
        LockSupport.parkNanos(300_000_000L);
        assertThat(c.capturedMessages()).noneMatch(m -> "8".equals(m.msgType()) && m.isSetField(150)
                && "F".equals(m.getString(150)));
    }
}
