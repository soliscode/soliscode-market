/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.NewAccountRequest;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.RfqRiskCheck;
import com.soliscode.market.refdata.InMemoryMembershipService;
import com.soliscode.market.session.artiogen.builder.QuoteEncoder;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0308 (Feature 011 Rules RK-4, RK-7) over the FIX wire: under AUTO_BEST the best quote whose trade
/// passes both sides' checks executes, and with none the RFQ ends with no trade; under
/// `market.rfq.risk.dealer-limit-refusal: WITHDRAW_QUOTE` a quote refused for its dealer's limits is
/// withdrawn. A venue of its own (profiles `topology-a-rfq-lifecycle`, `topology-a-rfq-auto-best` and
/// `topology-a-rfq-risk`; quoting closes after 2 s): ARTIOCLIENT1 requests, ARTIOCLIENT2 (Firm Beta)
/// and ARTIOCLIENT3 (Firm Epsilon) quote, each on an account that may be short 50 at most.
@Tag("system")
class RfqRiskAutoBestSystemTest extends RfqVenueSupport {

    private static final String RISK = "RFQRISK";

    @BeforeAll
    static void startTheVenue() throws Exception {
        startVenue(new String[] {"topology-a", "topology-a-rfq-lifecycle", "topology-a-rfq-auto-best",
            "topology-a-rfq-risk"}, "--market.rfq.risk.dealer-limit-refusal=WITHDRAW_QUOTE");
        InMemoryMembershipService membership = venue.getBean(InMemoryMembershipService.class);
        membership.createAccount(new NewAccountRequest(4202, 2, "BETASHORT", 0, 0, 0, 50, 0, 0, 0),
                Principal.SYSTEM, "T-0308 test setup").get();
        membership.createAccount(new NewAccountRequest(4205, 5, "EPSSHORT", 0, 0, 0, 50, 0, 0, 0),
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

    @Test
    @DisplayName("the best quote refused for its dealers limit is withdrawn and the next best trades")
    void theBestQuoteRefusedForItsDealersLimitIsWithdrawnAndTheNextBestTrades() {
        String quoteReqId = id("REQ");
        String rfq = open(quoteReqId, RISK, null);
        String best = id("Q");
        dealer.send(onAccount(quote(rfq, RISK, best, "40", null), "BETASHORT"));
        otherDealer().send(quote(rfq, RISK, id("Q"), "45", null));

        FixView fill = awaitWith(requester, "8", FixTags.EXEC_TYPE, "F");
        assertThat(fill.getString(31)).isEqualTo("45");
        assertThat(awaitQuoteStatusOf(dealer, best, "6").getString(58)).isEqualTo("Withdrawn by the venue");
        assertThat(dealer.capturedMessages()).noneMatch(m -> "8".equals(m.msgType()) && m.isSetField(150)
                && "F".equals(m.getString(150)));
    }

    @Test
    @DisplayName("with no quote passing the rfq ends with no trade and the requester is told why")
    void withNoQuotePassingTheRfqEndsWithNoTradeAndTheRequesterIsToldWhy() {
        String quoteReqId = id("REQ");
        String rfq = open(quoteReqId, RISK, null);
        dealer.send(onAccount(quote(rfq, RISK, id("Q"), "40", null), "BETASHORT"));
        otherDealer().send(onAccount(quote(rfq, RISK, id("Q"), "45", null), "EPSSHORT"));

        FixView ended = requester.awaitQuoteStatus(quoteReqId, "7", TIMEOUT);
        assertThat(ended.getString(58)).isEqualTo("No quote within the risk limits: " + RfqRiskCheck.DEALER_LIMIT_TEXT);
        assertThat(requester.capturedMessages()).noneMatch(m -> "8".equals(m.msgType()) && m.isSetField(150)
                && "F".equals(m.getString(150)));
    }

    private static QuoteEncoder onAccount(final QuoteEncoder q, final String account) {
        q.account(account);
        return q;
    }
}
