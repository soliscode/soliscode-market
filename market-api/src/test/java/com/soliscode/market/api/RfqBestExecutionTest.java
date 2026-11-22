/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.List;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// An RFQ's best-execution record: its copy from a view, its client ids, and the names of its codes.
@Tag("unit")
class RfqBestExecutionTest {

    private static final long RFQ_ID = 42L;
    private static final long QUOTE_ID = 7L;

    private static RfqBestExecution record(final int requesterParticipantId) {
        return new RfqBestExecution(1L, RFQ_ID, 3, 2, 100L, 1, requesterParticipantId, 5, 6, 0, 0, "BEST_PRICE",
                10L, 11L, 12L, 2L, RfqBestExecutionView.OUTCOME_TRADED, "", 70L, QUOTE_ID, 99L, 100L,
                RfqBestExecutionView.TRADE_SIDE_BUY, 98L, 8L, 2, 2, 2, 1, 1, 0, false, null, null, null,
                List.of(new RfqBestExecution.Dealer(11, 21, true, false, 5L, null),
                        new RfqBestExecution.Dealer(0, 22, false, true, 6L, null)),
                List.of(new RfqBestExecution.QuoteLine(QUOTE_ID, 11, 21, 1, 99L, 101L, 100L, 100L, 50L, 9L, 12L,
                        RfqBestExecutionView.END_EXECUTED, 1, 1, 1, null, null, null)));
    }

    /// A view that is not a [RfqBestExecution], answering as `delegate` does.
    private static RfqBestExecutionView viewOf(final RfqBestExecution delegate) {
        return (RfqBestExecutionView) Proxy.newProxyInstance(RfqBestExecutionView.class.getClassLoader(),
                new Class<?>[] {RfqBestExecutionView.class}, (proxy, method, args) -> {
                    try {
                        return method.invoke(delegate, args);
                    } catch (final InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    @Test
    @DisplayName("a copy of a record is the record itself")
    void aCopyOfARecordIsTheRecordItself() {
        RfqBestExecution r = record(4);
        assertThat(RfqBestExecution.copyOf(r)).isSameAs(r);
    }

    @Test
    @DisplayName("a copy of another view holds its every dealer and quote, with no client ids")
    void aCopyOfAnotherViewHoldsItsDealersAndQuotes() {
        RfqBestExecution r = record(4);
        RfqBestExecution copy = RfqBestExecution.copyOf(viewOf(r));
        assertThat(copy).isNotSameAs(r).isEqualTo(r);
        assertThat(copy.dealers()).hasSize(2);
        assertThat(copy.quotes()).singleElement().satisfies(q -> {
            assertThat(q.quoteId()).isEqualTo(QUOTE_ID);
            assertThat(q.end()).isEqualTo(RfqBestExecutionView.END_EXECUTED);
            assertThat(q.venueQuoteId()).isNull();
        });
    }

    @Test
    @DisplayName("client ids name the RFQ, its dealers and its quotes; the requester falls back to its CompID")
    void clientIdsNameTheRfqItsDealersAndQuotes() {
        RfqBestExecution named = record(4).withClientIds(new Ids(null));
        assertThat(named.venueRfqId()).isEqualTo("R42");
        assertThat(named.quoteReqId()).isEqualTo("QR-42");
        assertThat(named.requesterCompId()).as("no requester CompID by RFQ: by participant").isEqualTo("P4");
        assertThat(named.dealers()).extracting(RfqBestExecution.Dealer::compId)
                .as("a dealer with no participant id stays unnamed").containsExactly("P11", null);
        RfqBestExecution.QuoteLine q = named.quotes().getFirst();
        assertThat(q.venueQuoteId()).isEqualTo("Q7");
        assertThat(q.dealerCompId()).isEqualTo("DEALER-7");
        assertThat(q.dealerQuoteId()).isEqualTo("DQ-7");
        assertThat(q.bidPrice()).isEqualTo(99L);
    }

    @Test
    @DisplayName("the requester's CompID by RFQ wins, and a requester with no participant id stays unnamed")
    void theRequestersCompIdByRfqWins() {
        assertThat(record(4).withClientIds(new Ids("REQ")).requesterCompId()).isEqualTo("REQ");
        assertThat(record(0).withClientIds(new Ids(null)).requesterCompId()).isNull();
    }

    @Test
    @DisplayName("each outcome and end code has its name, and an unknown code is UNKNOWN")
    void eachCodeHasItsName() {
        assertThat(List.of(RfqBestExecutionView.OUTCOME_TRADED, RfqBestExecutionView.OUTCOME_EXPIRED,
                RfqBestExecutionView.OUTCOME_CANCELLED, RfqBestExecutionView.OUTCOME_ENDED_BY_VENUE,
                RfqBestExecutionView.OUTCOME_VENUE_RESTARTED, -1).stream().map(RfqBestExecutionView::outcomeName))
                .containsExactly("TRADED", "EXPIRED", "CANCELLED", "ENDED_BY_VENUE", "VENUE_RESTARTED", "UNKNOWN");
        assertThat(List.of(RfqBestExecutionView.END_STANDING, RfqBestExecutionView.END_EXECUTED,
                RfqBestExecutionView.END_REPLACED, RfqBestExecutionView.END_WITHDRAWN_BY_DEALER,
                RfqBestExecutionView.END_WITHDRAWN_BY_VENUE, RfqBestExecutionView.END_DEALER_DISCONNECTED,
                RfqBestExecutionView.END_EXPIRED, RfqBestExecutionView.END_PASSED, -1).stream()
                .map(RfqBestExecutionView::endName))
                .containsExactly("STANDING", "EXECUTED", "REPLACED", "WITHDRAWN_BY_DEALER", "WITHDRAWN_BY_VENUE",
                        "DEALER_DISCONNECTED", "EXPIRED", "PASSED", "UNKNOWN");
    }

    /// Ids that name participant `n` `Pn` and know the requester by RFQ as `requester`.
    private record Ids(@Nullable String requester) implements RfqClientIds {

        @Override
        public @Nullable String requesterCompId(final long rfqId) {
            return requester;
        }

        @Override
        public String quoteReqId(final long rfqId) {
            return "QR-" + rfqId;
        }

        @Override
        public String compIdOf(final int participantId) {
            return "P" + participantId;
        }

        @Override
        public String dealerCompIdOfQuote(final long quoteId) {
            return "DEALER-" + quoteId;
        }

        @Override
        public String dealerQuoteId(final long quoteId) {
            return "DQ-" + quoteId;
        }
    }
}
