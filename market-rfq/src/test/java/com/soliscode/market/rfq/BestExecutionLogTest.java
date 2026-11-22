/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.function.IntUnaryOperator;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.RfqBestExecutionView;
import com.soliscode.market.rfq.strategy.BestPriceStrategy;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0309 (RQ-9): the per-processor best-execution log: each hook, the cap (a new quote takes the slot
/// of the oldest quote no longer standing; a standing quote is never dropped), revisions, arrival order,
/// the ranks at the end, and the reset.
@Tag("unit")
class BestExecutionLogTest {

    private static final int A = 0x10000001;
    private static final int B = 0x10000002;
    private static final int C = 0x10000003;
    private static final int D = 0x10000004;
    private static final IntUnaryOperator PARTICIPANT = dealer -> dealer & 0xFF;

    private final BestExecutionLog log = new BestExecutionLog(3, 4);
    private final QuoteCollector collector = new QuoteCollector(4);
    private final QuoteSelector selector = new QuoteSelector(new BestPriceStrategy());

    private void open() {
        log.open(5L, 100, 0, 10L, 1, 11, 900, 7, RfqBestExecutionView.MODE_EXPLICIT,
                RfqBestExecutionView.PRESENTATION_LIVE, 2, 1_000L);
        log.invite(A, 501);
        log.invite(B, 502);
        log.invite(C, 501);
        log.invite(D, 0);
    }

    /// The quote accepted by the collector and the log, as the processor does.
    private void quote(final int dealer, final long id, final long bid, final long offer, final long validUntil,
                       final long timeMs) {
        quote(dealer, id, 1, bid, offer, validUntil, timeMs);
    }

    /// As [#quote(int, long, long, long, long, long)], of the QuoteType given (1 tradeable, 0 indicative).
    private void quote(final int dealer, final long id, final int kind, final long bid, final long offer,
                       final long validUntil, final long timeMs) {
        collector.addOrReplace(dealer, id, bid, offer, 10L, kind, validUntil, true);
        log.quoteAccepted(dealer, id, kind, bid, offer, 10L, 10L, validUntil, timeMs);
    }

    @Test
    @DisplayName("the cover is worked out at the trade as the best ranked standing quote other than the executed one "
            + "and finish keeps it")
    void theCoverIsWorkedOutAtTheTradeAsTheBestRankedStandingQuoteOtherThanTheExecutedOneAndFinishKeepsIt() {
        open();                                         // a buy: offers
        quote(A, 1L, 0, 0L, 97L, 0L, 1_001L);           // indicative: never the cover
        quote(C, 3L, 0L, 101L, 0L, 1_003L);             // the executed quote
        quote(D, 4L, 0L, 102L, 0L, 1_004L);

        log.executed(3L, 77L, 101L, 10L, 1_030L, collector, RfqBestExecutionView.TRADE_SIDE_BUY);

        assertThat(log.coverAtTrade()).as("worked out at the trade").isEqualTo(4L);
        log.finish(collector, selector, 0, Long.MAX_VALUE, PARTICIPANT, 9_999L);
        assertThat(log.coverQuoteId()).isEqualTo(4L);
        assertThat(log.coverPrice()).isEqualTo(102L);
        assertThat(log.offerRank(2)).as("the cover is the best ranked of the others").isEqualTo(2);
        assertThat(log.offerRank(1)).isEqualTo(1);
    }

    @Test
    @DisplayName("on a sell the cover is the best other bid and a tie goes to the quote received first")
    void onASellTheCoverIsTheBestOtherBidAndATieGoesToTheQuoteReceivedFirst() {
        log.open(5L, 100, 1, 10L, 1, 11, 900, 7, RfqBestExecutionView.MODE_EXPLICIT,
                RfqBestExecutionView.PRESENTATION_LIVE, 2, 1_000L);
        log.invite(A, 501);
        log.invite(B, 502);
        log.invite(C, 501);
        quote(A, 1L, 99L, 0L, 0L, 1_001L);
        quote(B, 2L, 98L, 0L, 0L, 1_002L);
        quote(C, 3L, 98L, 0L, 0L, 1_003L);

        log.executed(1L, 77L, 99L, 10L, 1_030L, collector, RfqBestExecutionView.TRADE_SIDE_SELL);

        assertThat(log.coverAtTrade()).isEqualTo(2L);
        log.finish(collector, selector, 1, Long.MAX_VALUE, PARTICIPANT, 9_999L);
        assertThat(log.coverPrice()).isEqualTo(98L);
        assertThat(log.bidRank(1)).isEqualTo(2);
    }

    @Test
    @DisplayName("with no other firm quote standing there is no cover")
    void withNoOtherFirmQuoteStandingThereIsNoCover() {
        open();
        quote(A, 1L, 0L, 100L, 0L, 1_001L);
        quote(B, 2L, 0, 0L, 99L, 0L, 1_002L);           // indicative
        quote(C, 3L, 0L, 98L, 1_030L, 1_003L);          // its ValidUntilTime is the trade's time: not standing

        log.executed(1L, 77L, 100L, 10L, 1_030L, collector, RfqBestExecutionView.TRADE_SIDE_BUY);

        assertThat(log.coverAtTrade()).isZero();
        log.finish(collector, selector, 0, Long.MAX_VALUE, PARTICIPANT, 9_999L);
        assertThat(log.coverQuoteId()).isZero();
        assertThat(log.coverPrice()).isZero();
    }

    @Test
    @DisplayName("the log opens only when asked and the request is kept")
    void theLogOpensOnlyWhenAskedAndTheRequestIsKept() {
        assertThat(log.opened()).isFalse();

        open();

        assertThat(log.opened()).isTrue();
        assertThat(log.rfqId()).isEqualTo(5L);
        assertThat(log.instrumentId()).isEqualTo(100);
        assertThat(log.quantity()).isEqualTo(10L);
        assertThat(log.requesterParticipantId()).isEqualTo(11);
        assertThat(log.requesterFirmId()).isEqualTo(900);
        assertThat(log.requesterAccountId()).isEqualTo(7);
        assertThat(log.openTimeMs()).isEqualTo(1_000L);
        assertThat(log.firmsAsked()).isEqualTo(2);
        assertThat(log.dealersAsked()).isEqualTo(4);
        assertThat(log.dealerFirmId(1)).isEqualTo(502);
    }

    @Test
    @DisplayName("when full a new quote takes the oldest slot no longer standing never a standing one and the drop is "
            + "counted")
    void whenFullANewQuoteTakesTheOldestSlotNoLongerStandingNeverAStandingOneAndTheDropIsCounted() {
        open();
        quote(A, 1L, 90L, 100L, 0L, 1_001L);
        quote(B, 2L, 90L, 101L, 0L, 1_002L);
        quote(B, 3L, 90L, 102L, 0L, 1_003L);   // replaces 2
        quote(C, 4L, 90L, 103L, 0L, 1_004L);   // full: takes 2's slot

        assertThat(log.quoteCount()).isEqualTo(3);
        assertThat(ids()).containsExactly(1L, 3L, 4L);
        assertThat(log.arrivalOf(0)).isEqualTo(1L);
        assertThat(log.arrivalOf(1)).isEqualTo(3L);
        assertThat(log.arrivalOf(2)).isEqualTo(4L);
        assertThat(log.quotesNotListed()).isEqualTo(1);

        quote(D, 5L, 90L, 104L, 0L, 1_005L);   // every listed quote stands: this one is not listed

        assertThat(ids()).containsExactly(1L, 3L, 4L);
        assertThat(log.quotesNotListed()).isEqualTo(2);

        log.quoteEnded(1L, RfqBestExecutionView.END_WITHDRAWN_BY_DEALER, 1_006L);
        quote(A, 6L, 90L, 99L, 0L, 1_007L);    // takes 1's slot

        assertThat(ids()).containsExactly(3L, 4L, 6L);
        assertThat(log.quotesNotListed()).isEqualTo(3);
    }

    @Test
    @DisplayName("a revision ends the dealers standing quote replaced and keeps the first response")
    void aRevisionEndsTheDealersStandingQuoteReplacedAndKeepsTheFirstResponse() {
        open();
        quote(A, 1L, 90L, 100L, 0L, 1_001L);
        quote(A, 2L, 91L, 99L, 0L, 1_005L);

        assertThat(log.quoteEnd(0)).isEqualTo(RfqBestExecutionView.END_REPLACED);
        assertThat(log.endedTimeMs(0)).isEqualTo(1_005L);
        assertThat(log.quoteEnd(1)).isEqualTo(RfqBestExecutionView.END_STANDING);
        assertThat(log.endedTimeMs(1)).isZero();
        assertThat(log.dealerFirstResponseTimeMs(0)).isEqualTo(1_001L);
        assertThat(log.dealerQuoted(0)).isTrue();
        assertThat(log.quoteDealerFirmId(1)).isEqualTo(501);
        assertThat(log.bidSize(1)).isEqualTo(10L);
        assertThat(log.offerSize(1)).isEqualTo(10L);
    }

    @Test
    @DisplayName("a pass is the dealers first response when it had none and ends its standing quote")
    void aPassIsTheDealersFirstResponseWhenItHadNoneAndEndsItsStandingQuote() {
        open();
        quote(A, 1L, 90L, 100L, 0L, 1_001L);
        log.dealerPassed(A, 1_002L);
        log.dealerPassed(B, 1_003L);

        assertThat(log.quoteEnd(0)).isEqualTo(RfqBestExecutionView.END_PASSED);
        assertThat(log.endedTimeMs(0)).isEqualTo(1_002L);
        assertThat(log.dealerFirstResponseTimeMs(0)).isEqualTo(1_001L);
        assertThat(log.dealerFirstResponseTimeMs(1)).isEqualTo(1_003L);
        assertThat(log.dealerPassed(1)).isTrue();
    }

    @Test
    @DisplayName("the trade and the end quoting closed once and no end after a trade")
    void theTradeAndTheEndQuotingClosedOnceAndNoEndAfterATrade() {
        open();
        quote(A, 1L, 90L, 100L, 0L, 1_001L);
        quote(B, 2L, 95L, 101L, 0L, 1_002L);
        log.quotingClosed(1_010L);
        log.quotingClosed(1_020L);
        log.executed(1L, 77L, 100L, 10L, 1_030L, collector, RfqBestExecutionView.TRADE_SIDE_BUY);
        log.ended(RfqBestExecutionView.OUTCOME_EXPIRED, "late", 1_040L);

        log.finish(collector, selector, 0, Long.MAX_VALUE, PARTICIPANT, 9_999L);

        assertThat(log.quotingClosedTimeMs()).isEqualTo(1_010L);
        assertThat(log.outcome()).isEqualTo(RfqBestExecutionView.OUTCOME_TRADED);
        assertThat(log.endText()).isEmpty();
        assertThat(log.endTimeMs()).isEqualTo(1_030L);
        assertThat(log.timeInCompetitionMs()).isEqualTo(30L);
        assertThat(log.tradeId()).isEqualTo(77L);
        assertThat(log.executedQuoteId()).isEqualTo(1L);
        assertThat(log.quoteEnd(0)).isEqualTo(RfqBestExecutionView.END_EXECUTED);
        assertThat(log.offerRank(0)).as("the executed quote is ranked").isEqualTo(1);
        assertThat(log.coverQuoteId()).isEqualTo(2L);
        assertThat(log.coverPrice()).isEqualTo(101L);
        assertThat(log.dealerParticipantId(0)).isEqualTo(1);
        assertThat(log.quoteDealerParticipantId(1)).isEqualTo(2);
        assertThat(log.dealersQuoting()).isEqualTo(2);
        assertThat(log.dealersAnswering()).isEqualTo(2);
    }

    @Test
    @DisplayName("at the end a live quote past its valid until time ends expired at it and the ranks are over standing "
            + "quotes only")
    void atTheEndALiveQuotePastItsValidUntilTimeEndsExpiredAtItAndTheRanksAreOverStandingQuotesOnly() {
        open();
        quote(A, 1L, 95L, 99L, 1_500L, 1_001L);
        quote(B, 2L, 92L, 101L, 0L, 1_002L);
        quote(C, 3L, 92L, 100L, 3_000L, 1_002L);
        log.ended(RfqBestExecutionView.OUTCOME_CANCELLED, "The requester passed", 2_000L);

        log.finish(collector, selector, 0, Long.MAX_VALUE, PARTICIPANT, 9_999L);

        assertThat(log.endTimeMs()).as("the end recorded, not the fallback").isEqualTo(2_000L);
        assertThat(log.quoteEnd(0)).isEqualTo(RfqBestExecutionView.END_EXPIRED);
        assertThat(log.endedTimeMs(0)).isEqualTo(1_500L);
        assertThat(log.offerRank(0)).isZero();
        assertThat(log.bidRank(0)).isZero();
        assertThat(log.strategyRank(0)).isZero();
        assertThat(log.offerRank(1)).isEqualTo(2);
        assertThat(log.offerRank(2)).isEqualTo(1);
        // Equal bids at one time: by arrival.
        assertThat(log.bidRank(1)).isEqualTo(1);
        assertThat(log.bidRank(2)).isEqualTo(2);
        assertThat(log.strategyRank(1)).isEqualTo(2);
        assertThat(log.strategyRank(2)).isEqualTo(1);
        assertThat(log.coverPrice()).isZero();
    }

    @Test
    @DisplayName("reset clears the rfq and keeps the run")
    void resetClearsTheRfqAndKeepsTheRun() {
        log.identify("WEIGHTED", 42L);
        open();
        quote(A, 1L, 90L, 100L, 0L, 1_001L);
        log.ended(RfqBestExecutionView.OUTCOME_EXPIRED, "No quotes", 1_100L);

        log.reset();

        assertThat(log.opened()).isFalse();
        assertThat(log.quoteCount()).isZero();
        assertThat(log.dealerCount()).isZero();
        assertThat(log.rfqId()).isZero();
        assertThat(log.endText()).isEmpty();
        assertThat(log.quotesNotListed()).isZero();
        assertThat(log.selectionStrategy()).isEqualTo("WEIGHTED");
        assertThat(log.venueStartTimeMs()).isEqualTo(42L);
    }

    @Test
    @DisplayName("resize sets the quote slots")
    void resizeSetsTheQuoteSlots() {
        log.resize(5);

        assertThat(log.capacity()).isEqualTo(5);
        assertThat(BestExecutionLog.defaultMaxQuotes(8)).isEqualTo(64);
        assertThat(BestExecutionLog.defaultMaxQuotes(200)).isEqualTo(200);
    }

    private long[] ids() {
        long[] ids = new long[log.quoteCount()];
        for (int i = 0; i < ids.length; i++) {
            ids[i] = log.quoteId(i);
        }
        return ids;
    }
}
