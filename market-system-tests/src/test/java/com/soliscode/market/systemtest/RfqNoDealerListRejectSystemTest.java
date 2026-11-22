/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0352 over the FIX wire: with `market.rfq.no-dealer-list: REJECT` (profile
/// `topology-a-rfq-reject-unlisted`), a QuoteRequest on an instrument that names no dealer list
/// (RFQEVERY) is refused, 658=8, while dealers are logged on; an instrument whose group names its
/// dealers (RFQSET) is quoted as before.
///
/// ARTIOCLIENT1 requests; ARTIOCLIENT2 and ARTIOCLIENT3, firm sessions with RFQ role BOTH, may quote.
@Tag("system")
class RfqNoDealerListRejectSystemTest extends RfqVenueSupport {

    @BeforeAll
    static void startTheVenue() throws Exception {
        startVenue("topology-a", "topology-a-rfq-settings", "topology-a-rfq-reject-unlisted");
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

    @Test
    @DisplayName("an instrument naming no list is refused while dealers are logged on")
    void anInstrumentNamingNoListIsRefusedWhileDealersAreLoggedOn() {
        String quoteReqId = id("REJ");
        requester.send(request(quoteReqId, "RFQEVERY", null));

        FixView refused = awaitWith(requester, "AG", FixTags.QUOTE_REQ_ID, quoteReqId);
        assertThat(refused.getString(658)).as("No Market for Instrument").isEqualTo("8");
        assertThat(refused.getString(FixTags.TEXT)).isEqualTo("No dealer list for this instrument");
        LockSupport.parkNanos(500_000_000L); // the time an invitation would take to arrive
        assertThat(dealer.capturedMessages()).noneMatch(m -> "R".equals(m.msgType()));
        assertThat(otherDealer().capturedMessages()).noneMatch(m -> "R".equals(m.msgType()));
    }

    @Test
    @DisplayName("an instrument whose group names its dealers is quoted as before")
    void anInstrumentWhoseGroupNamesItsDealersIsQuotedAsBefore() {
        String quoteReqId = id("LST");
        requester.send(request(quoteReqId, "RFQSET", null));

        requester.awaitQuoteStatus(quoteReqId, "0", TIMEOUT);
        venueRfq(dealer, "RFQSET");
    }
}
