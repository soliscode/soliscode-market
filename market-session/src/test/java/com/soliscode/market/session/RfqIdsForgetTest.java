/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0425: what [RfqIds] forgets with an RFQ it no longer has room for (ADR 044): the requester's
/// QuoteReqID, the dealers' QuoteIDs and the QuoteRespIDs used on it; and a list forgotten whole.
@Tag("unit")
class RfqIdsForgetTest {

    private static final int REQUESTER = 1;
    private static final int DEALER = 2;

    @Test
    @DisplayName("the oldest RFQ is forgotten with its quotes and response ids, the others kept")
    void theOldestRfqIsForgottenWithItsQuotesAndResponseIds() {
        RfqIds ids = new RfqIds(2);
        long a = ids.openRfq(REQUESTER, "QR-A", 1);
        ids.newQuote("DLR", DEALER, "DQ-A1", a);
        ids.newQuote("DLR", DEALER, "DQ-A2", a);
        assertThat(ids.claimQuoteRespId(REQUESTER, "REQ", "RESP-A", a)).isTrue();
        long b = ids.openRfq(REQUESTER, "QR-B", 1);
        ids.newQuote("DLR", DEALER, "DQ-B", b);

        ids.openRfq(REQUESTER, "QR-C", 1);

        assertThat(ids.requesterRfq(REQUESTER, "QR-A")).isNull();
        assertThat(ids.rfq(a)).isNull();
        assertThat(ids.dealerQuote("DLR", "DQ-A1")).isNull();
        assertThat(ids.dealerQuote("DLR", "DQ-A2")).isNull();
        assertThat(ids.isUsed(REQUESTER, "REQ", "RESP-A")).as("its QuoteRespID may be used again").isFalse();
        assertThat(ids.dealerQuote("DLR", "DQ-B")).as("the dealer's other quote").isNotNull();
        assertThat(ids.requesterRfq(REQUESTER, "QR-B")).isNotNull();
    }

    @Test
    @DisplayName("a dealer whose last quote is forgotten is forgotten too")
    void aDealerWhoseLastQuoteIsForgottenIsForgottenToo() {
        RfqIds ids = new RfqIds(1);
        long a = ids.openRfq(REQUESTER, "QR-A", 1);
        ids.newQuote("DLR", DEALER, "DQ-A", a);
        ids.openRfq(REQUESTER, "QR-B", 1);

        assertThat(ids.dealerQuote("DLR", "DQ-A")).isNull();
        assertThat(ids.isUsed(DEALER, "DLR", "DQ-A")).isFalse();
    }

    @Test
    @DisplayName("a list is forgotten whole when its oldest line would be")
    void aListIsForgottenWholeWhenItsOldestLineWouldBe() {
        RfqIds ids = new RfqIds(2);
        RfqIds.RfqList list = ids.openList(REQUESTER, "LIST-1", "REQ", false, new int[] {1, 2}, new int[] {0, 1});
        assertThat(list).isNotNull();
        long line2 = list.lineRfqId(1);
        ids.newQuote("DLR", DEALER, "DQ-L2", line2);

        long next = ids.openRfq(REQUESTER, "QR-N", 1);

        assertThat(ids.requesterList(REQUESTER, "LIST-1")).isNull();
        assertThat(ids.rfq(list.lineRfqId(0))).isNull();
        assertThat(ids.rfq(line2)).as("every line").isNull();
        assertThat(ids.dealerQuote("DLR", "DQ-L2")).isNull();
        assertThat(ids.rfq(next)).isNotNull();

        ids.openRfq(REQUESTER, "QR-O", 1);
        assertThat(ids.rfq(next)).as("the list's second line went with it, so this is the oldest now").isNotNull();
    }
}
