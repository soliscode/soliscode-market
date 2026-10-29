package com.soliscode.market.session;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0301: the RFQ id store. The clients' own ids are per session; the venue's ids are `R…` and
/// `Q…`; QuoteIDs and QuoteRespIDs share one space per session; memory is bounded.
@Tag("unit")
class RfqIdsTest {

    private final RfqIds ids = new RfqIds(2);

    @Test
    void aQuoteReqId_isPerSession() {
        long first = ids.openRfq(1, "QR-1", 7);
        assertThat(first).isPositive();
        assertThat(ids.openRfq(1, "QR-1", 7)).as("the same session again").isEqualTo(-1L);
        assertThat(ids.openRfq(2, "QR-1", 7)).as("another session").isPositive();
        assertThat(ids.requesterRfq(1, "QR-1")).isNotNull().extracting(RfqIds.Rfq::rfqId).isEqualTo(first);
        assertThat(ids.requesterRfq(3, "QR-1")).isNull();
    }

    @Test
    void dealersName_theRfqByTheVenuesId() {
        long rfqId = ids.openRfq(1, "QR-1", 7);
        assertThat(RfqIds.venueRfqId(rfqId)).isEqualTo("R" + rfqId);
        assertThat(ids.dealerRfq("R" + rfqId)).isNotNull();
        assertThat(ids.dealerRfq("QR-1")).isNull();
        assertThat(ids.dealerRfq("R")).isNull();
        assertThat(ids.dealerRfq("Rx1")).isNull();
    }

    @Test
    void aDealersQuoteIds_andQuoteRespIds_shareOneSpacePerSession() {
        long rfqId = ids.openRfq(1, "QR-1", 7);
        assertThat(ids.newQuote(2, "ABC", rfqId)).isPositive();
        assertThat(ids.newQuote(2, "ABC", rfqId)).isEqualTo(-1L);
        assertThat(ids.newQuote(3, "ABC", rfqId)).as("another dealer").isPositive();
        assertThat(ids.claimQuoteRespId(2, "ABC", rfqId)).as("its own QuoteID").isFalse();
        assertThat(ids.claimQuoteRespId(1, "RESP-1", rfqId)).isTrue();
        assertThat(ids.claimQuoteRespId(1, "RESP-1", rfqId)).isFalse();
        assertThat(ids.isUsed(2, "ABC")).as("not a ClOrdID for it").isTrue();
        assertThat(ids.isUsed(1, "ABC")).isFalse();
    }

    @Test
    void theRequester_namesAQuoteByTheVenuesId_orTheDealersWhenUnambiguous() {
        long rfqId = ids.openRfq(1, "QR-1", 7);
        long q1 = ids.newQuote(2, "SAME", rfqId);
        assertThat(ids.requesterQuote(rfqId, RfqIds.venueQuoteId(q1))).isNotNull()
                .extracting(RfqIds.Quote::quoteId).isEqualTo(q1);
        assertThat(ids.requesterQuote(rfqId, "SAME")).isNotNull().extracting(RfqIds.Quote::quoteId).isEqualTo(q1);

        ids.newQuote(3, "SAME", rfqId);
        assertThat(ids.requesterQuote(rfqId, "SAME")).as("two dealers sent the same id").isNull();
        assertThat(ids.requesterQuote(rfqId + 99, RfqIds.venueQuoteId(q1))).as("another RFQ").isNull();
    }

    @Test
    void theOldestRfq_isForgotten_withItsQuotesAndIds() {
        long first = ids.openRfq(1, "QR-1", 7);
        long quote = ids.newQuote(2, "Q-A", first);
        ids.claimQuoteRespId(1, "RESP-1", first);
        ids.openRfq(1, "QR-2", 7);
        ids.openRfq(1, "QR-3", 7);

        assertThat(ids.rfq(first)).isNull();
        assertThat(ids.quote(quote)).isNull();
        assertThat(ids.requesterRfq(1, "QR-1")).isNull();
        assertThat(ids.isUsed(2, "Q-A")).isFalse();
        assertThat(ids.isUsed(1, "RESP-1")).isFalse();
        assertThat(ids.openRfq(1, "QR-1", 7)).as("the id may be used again").isPositive();
    }
}
