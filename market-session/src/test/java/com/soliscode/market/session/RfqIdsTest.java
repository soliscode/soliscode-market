/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0301: the RFQ id store. A requester's ids are per session, a dealer's QuoteIDs per dealer
/// (T-0353); the venue's ids are `R…` and `Q…`; QuoteIDs and QuoteRespIDs share one space per
/// session; memory is bounded.
@Tag("unit")
class RfqIdsTest {

    private final RfqIds ids = new RfqIds(2);

    @Test
    @DisplayName("a quote req id is per session")
    void aQuoteReqIdIsPerSession() {
        long first = ids.openRfq(1, "QR-1", 7);
        assertThat(first).isPositive();
        assertThat(ids.openRfq(1, "QR-1", 7)).as("the same session again").isEqualTo(-1L);
        assertThat(ids.openRfq(2, "QR-1", 7)).as("another session").isPositive();
        assertThat(ids.requesterRfq(1, "QR-1")).isNotNull().extracting(RfqIds.Rfq::rfqId).isEqualTo(first);
        assertThat(ids.requesterRfq(3, "QR-1")).isNull();
    }

    @Test
    @DisplayName("dealers name the rfq by the venues id")
    void dealersNameTheRfqByTheVenuesId() {
        long rfqId = ids.openRfq(1, "QR-1", 7);
        assertThat(RfqIds.venueRfqId(rfqId)).isEqualTo("R" + rfqId);
        assertThat(ids.dealerRfq("R" + rfqId)).isNotNull();
        assertThat(ids.dealerRfq("QR-1")).isNull();
        assertThat(ids.dealerRfq("R")).isNull();
        assertThat(ids.dealerRfq("Rx1")).isNull();
    }

    @Test
    @DisplayName("a dealers quote ids and quote resp ids share one space per session")
    void aDealersQuoteIdsAndQuoteRespIdsShareOneSpacePerSession() {
        long rfqId = ids.openRfq(1, "QR-1", 7);
        assertThat(ids.newQuote("D2", 2, "ABC", rfqId)).isPositive();
        assertThat(ids.newQuote("D2", 2, "ABC", rfqId)).isEqualTo(-1L);
        assertThat(ids.newQuote("D3", 3, "ABC", rfqId)).as("another dealer").isPositive();
        assertThat(ids.claimQuoteRespId(2, "D2", "ABC", rfqId)).as("its own QuoteID").isFalse();
        assertThat(ids.claimQuoteRespId(1, "REQ", "RESP-1", rfqId)).isTrue();
        assertThat(ids.claimQuoteRespId(1, "REQ", "RESP-1", rfqId)).isFalse();
        assertThat(ids.newQuote("REQ", 1, "RESP-1", rfqId)).as("its own QuoteRespID").isEqualTo(-1L);
        assertThat(ids.isUsed(2, "D2", "ABC")).as("not a ClOrdID for it").isTrue();
        assertThat(ids.isUsed(1, "REQ", "ABC")).isFalse();
        assertThat(ids.isUsed(1, "REQ", "RESP-1")).isTrue();
    }

    /// T-0353: a dealer's QuoteIDs are the dealer's, not its logon's: on a new session (a new session
    /// id) a QuoteID it used before is still taken, still names its quote, and is no ClOrdID for it.
    @Test
    @DisplayName("a dealers quote ids outlive its logon")
    void aDealersQuoteIdsOutliveItsLogon() {
        long rfqId = ids.openRfq(1, "QR-1", 7);
        long quote = ids.newQuote("D2", 2, "ABC", rfqId);

        assertThat(ids.newQuote("D2", 5, "ABC", rfqId)).as("the same dealer, logged on again").isEqualTo(-1L);
        assertThat(ids.dealerQuote("D2", "ABC")).isNotNull().extracting(RfqIds.Quote::quoteId).isEqualTo(quote);
        assertThat(ids.dealerQuote("D3", "ABC")).as("another dealer").isNull();
        assertThat(ids.isUsed(5, "D2", "ABC")).isTrue();
        assertThat(ids.quote(quote)).isNotNull().extracting(RfqIds.Quote::dealer).isEqualTo("D2");
        assertThat(ids.newQuote("D2", 5, "XYZ", rfqId)).as("a new id on the new logon").isPositive();
    }

    @Test
    @DisplayName("the requester names a quote by the venues id only")
    void theRequesterNamesAQuoteByTheVenuesIdOnly() {
        long rfqId = ids.openRfq(1, "QR-1", 7);
        long q1 = ids.newQuote("D2", 2, "SAME", rfqId);
        assertThat(ids.requesterQuote(rfqId, RfqIds.venueQuoteId(q1))).isNotNull()
                .extracting(RfqIds.Quote::quoteId).isEqualTo(q1);
        assertThat(ids.requesterQuote(rfqId, "SAME")).as("the dealer's own QuoteID (T-0302)").isNull();
        assertThat(ids.requesterQuote(rfqId + 99, RfqIds.venueQuoteId(q1))).as("another RFQ").isNull();
    }

    @Test
    @DisplayName("the oldest rfq is forgotten with its quotes and ids")
    void theOldestRfqIsForgottenWithItsQuotesAndIds() {
        long first = ids.openRfq(1, "QR-1", 7);
        long quote = ids.newQuote("D2", 2, "Q-A", first);
        ids.claimQuoteRespId(1, "REQ", "RESP-1", first);
        ids.openRfq(1, "QR-2", 7);
        ids.openRfq(1, "QR-3", 7);

        assertThat(ids.rfq(first)).isNull();
        assertThat(ids.quote(quote)).isNull();
        assertThat(ids.requesterRfq(1, "QR-1")).isNull();
        assertThat(ids.isUsed(2, "D2", "Q-A")).isFalse();
        assertThat(ids.dealerQuote("D2", "Q-A")).isNull();
        assertThat(ids.newQuote("D2", 7, "Q-A", ids.openRfq(1, "QR-4", 7))).as("released for the dealer").isPositive();
        assertThat(ids.isUsed(1, "REQ", "RESP-1")).isFalse();
        assertThat(ids.openRfq(1, "QR-1", 7)).as("the id may be used again").isPositive();
    }
}
