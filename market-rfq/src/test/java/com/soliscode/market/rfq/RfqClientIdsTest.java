/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// ADR 065 (T-0310, section 4): a client id is forgotten once its RFQ is no longer remembered, whatever the
/// order the ids were sent in.
@Tag("unit")
class RfqClientIdsTest {

    private static final int SESSION = 3;
    private static final int DEALER = 7;

    private final RfqClientIds ids = new RfqClientIds();

    @Test
    @DisplayName("a quote id on an older rfq sent after one on a newer rfq is forgotten with its rfq")
    void aQuoteIdOnAnOlderRfqSentAfterOneOnANewerRfqIsForgottenWithItsRfq() {
        ids.claimQuoteId(DEALER, "Q5", 5L, 10L);
        ids.claimQuoteId(DEALER, "Q3", 3L, 11L);

        ids.forgetUpTo(3L);

        assertThat(ids.quote(DEALER, "Q3")).isNull();
        assertThat(ids.quoteIdUsed(DEALER, SESSION, "Q3")).isFalse();
        assertThat(ids.quote(DEALER, "Q5")).isEqualTo(new RfqClientIds.DealerQuote(5L, 10L));
        assertThat(ids.size()).isOne();
    }

    @Test
    @DisplayName("a quote resp id on an older rfq sent after one on a newer rfq is forgotten with its rfq")
    void aQuoteRespIdOnAnOlderRfqSentAfterOneOnANewerRfqIsForgottenWithItsRfq() {
        ids.claimQuoteRespId(SESSION, "R5", 5L);
        ids.claimQuoteRespId(SESSION, "R3", 3L);

        ids.forgetUpTo(4L);

        assertThat(ids.quoteRespIdUsed(SESSION, DEALER, "R3")).isFalse();
        assertThat(ids.quoteRespIdUsed(SESSION, DEALER, "R5")).isTrue();
    }

    @Test
    @DisplayName("an id claimed again on a new logon with a later rfq outlives the old claim")
    void anIdClaimedAgainOnANewLogonWithALaterRfqOutlivesTheOldClaim() {
        ids.claimQuoteReqId(SESSION, "REQ", 1L);
        ids.forgetSession(SESSION);
        ids.claimQuoteReqId(SESSION, "REQ", 2L);

        ids.forgetUpTo(1L);
        assertThat(ids.quoteReqIdUsed(SESSION, "REQ")).isTrue();

        ids.forgetUpTo(2L);
        assertThat(ids.quoteReqIdUsed(SESSION, "REQ")).isFalse();
        assertThat(ids.size()).isZero();
    }

    @Test
    @DisplayName("a quote id claimed again by the dealer with a later rfq outlives the old claim")
    void aQuoteIdClaimedAgainByTheDealerWithALaterRfqOutlivesTheOldClaim() {
        ids.claimQuoteId(DEALER, "Q", 1L, 1L);
        ids.claimQuoteId(DEALER, "Q", 2L, 2L);
        ids.claimQuoteId(DEALER + 1, "Q", 1L, 3L);

        ids.forgetUpTo(1L);

        assertThat(ids.quote(DEALER, "Q")).isEqualTo(new RfqClientIds.DealerQuote(2L, 2L));
        assertThat(ids.quote(DEALER + 1, "Q")).isNull();
    }
}
