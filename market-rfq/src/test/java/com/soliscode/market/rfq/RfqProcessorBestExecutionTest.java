/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.RfqBestExecution;
import com.soliscode.market.api.RfqBestExecution.QuoteLine;
import com.soliscode.market.api.RfqBestExecutionView;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqDealerFeedback;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.RfqRiskCheck;
import com.soliscode.market.rfq.strategy.BestPriceAndSizeStrategy;
import com.soliscode.market.rfq.strategy.BestPriceStrategy;
import com.soliscode.market.rfq.strategy.WeightedStrategy;

import static com.soliscode.market.rfq.BestExecutionFixture.DEALER_A;
import static com.soliscode.market.rfq.BestExecutionFixture.DEALER_B;
import static com.soliscode.market.rfq.BestExecutionFixture.DEALER_C;
import static com.soliscode.market.rfq.BestExecutionFixture.FIRM_X;
import static com.soliscode.market.rfq.BestExecutionFixture.FIRM_Y;
import static com.soliscode.market.rfq.BestExecutionFixture.INSTRUMENT;
import static com.soliscode.market.rfq.BestExecutionFixture.QTY;
import static com.soliscode.market.rfq.BestExecutionFixture.REQUESTER_PARTICIPANT;
import static com.soliscode.market.rfq.BestExecutionFixture.START;
import static com.soliscode.market.rfq.BestExecutionFixture.WINDOW_SECONDS;
import static com.soliscode.market.rfq.BestExecutionFixture.quoteOf;
import static org.assertj.core.api.Assertions.assertThat;

/// T-0309 (RQ-9, Feature 011 design "The best-execution record"): what the RFQ processor captures of
/// each RFQ's competition, as the record journaled when the RFQ is released shows it: the quotes with
/// their times, ends and ranks, the cover, the dealers and the counts, the outcome.
@Tag("unit")
class RfqProcessorBestExecutionTest {

    private static final long CLOSE = START + WINDOW_SECONDS * 1000L;

    private final BestExecutionFixture f = new BestExecutionFixture();

    @Test
    @DisplayName("a buy ranks both sides ties by receipt then arrival the cover is the best other offer and live "
            + "acceptance leaves no close")
    void aBuyRanksBothSidesTiesByReceiptThenArrivalTheCoverIsTheBestOtherOfferAndLiveAcceptanceLeavesNoClose() {
        f.engine();
        f.request(1, 0 /* buy */, START);
        f.quote(1, DEALER_A, 11, 99_000L, 100_000L, START + 1_000L);
        f.quote(1, DEALER_B, 12, 99_500L, 100_000L, START + 2_000L);
        f.quote(1, DEALER_C, 13, 99_500L, 101_000L, START + 2_000L);

        f.accept(1, 12, START + 5_000L);

        RfqBestExecution r = f.record();
        assertThat(r.outcome()).isEqualTo(RfqBestExecutionView.OUTCOME_TRADED);
        assertThat(r.endText()).isEmpty();
        assertThat(r.tradeId()).isNotZero();
        assertThat(r.executedQuoteId()).isEqualTo(12L);
        assertThat(r.tradePrice()).isEqualTo(100_000L);
        assertThat(r.tradeQuantity()).isEqualTo(QTY);
        assertThat(r.openTimeMs()).isEqualTo(START);
        assertThat(r.endTimeMs()).isEqualTo(START + 5_000L);
        assertThat(r.timeInCompetitionMs()).isEqualTo(5_000L);
        assertThat(r.quotingClosedTimeMs()).as("accepted while quoting was open (LIVE)").isZero();
        assertThat(r.presentation()).isEqualTo(RfqBestExecutionView.PRESENTATION_LIVE);
        assertThat(r.executionMode()).isEqualTo(RfqBestExecutionView.MODE_EXPLICIT);
        assertThat(r.incomplete()).isFalse();

        assertThat(r.quotes()).extracting(QuoteLine::quoteId).containsExactly(11L, 12L, 13L);
        assertThat(r.quotes()).extracting(QuoteLine::offerRank).containsExactly(1, 2, 3);
        assertThat(r.quotes()).extracting(QuoteLine::bidRank).containsExactly(3, 1, 2);
        assertThat(r.quotes()).extracting(QuoteLine::strategyRank).containsExactly(1, 2, 3);
        assertThat(r.quotes()).extracting(QuoteLine::end).containsExactly(RfqBestExecutionView.END_STANDING,
                RfqBestExecutionView.END_EXECUTED, RfqBestExecutionView.END_STANDING);
        assertThat(r.quotes()).extracting(QuoteLine::receivedTimeMs)
                .containsExactly(START + 1_000L, START + 2_000L, START + 2_000L);
        assertThat(quoteOf(r, 12).endedTimeMs()).isEqualTo(START + 5_000L);
        assertThat(quoteOf(r, 11).endedTimeMs()).isZero();
        assertThat(r.coverQuoteId()).isEqualTo(11L);
        assertThat(r.coverPrice()).isEqualTo(100_000L);
    }

    @Test
    @DisplayName("a sell the cover is the best other bid")
    void aSellTheCoverIsTheBestOtherBid() {
        f.engine();
        f.request(1, 1 /* sell */, START);
        f.quote(1, DEALER_A, 11, 99_000L, 0L, START + 1_000L);
        f.quote(1, DEALER_B, 12, 99_500L, 0L, START + 2_000L);
        f.quote(1, DEALER_C, 13, 98_000L, 0L, START + 3_000L);

        f.accept(1, 12, START + 4_000L);

        RfqBestExecution r = f.record();
        assertThat(r.side()).isEqualTo(1);
        assertThat(r.tradePrice()).isEqualTo(99_500L);
        assertThat(r.quotes()).extracting(QuoteLine::bidRank).containsExactly(2, 1, 3);
        assertThat(r.quotes()).extracting(QuoteLine::offerRank).containsOnly(0);
        assertThat(r.quotes()).extracting(QuoteLine::strategyRank).containsExactly(2, 1, 3);
        assertThat(r.coverQuoteId()).isEqualTo(11L);
        assertThat(r.coverPrice()).isEqualTo(99_000L);
    }

    /// Acceptance box 2 (Rule BX-3): the cover is captured whatever losing dealers are told; under
    /// dealer-feedback NONE they are told nothing of the trade, and the record is the same.
    @Test
    @DisplayName("the cover is captured whatever losing dealers are told")
    void theCoverIsCapturedWhateverLosingDealersAreTold() {
        f.feedback = RfqDealerFeedback.NONE;
        f.engine();
        f.request(1, 1 /* sell */, START);
        f.quote(1, DEALER_A, 11, 99_000L, 0L, START + 1_000L);
        f.quote(1, DEALER_B, 12, 99_500L, 0L, START + 2_000L);
        f.quote(1, DEALER_C, 13, 98_000L, 0L, START + 3_000L);

        f.accept(1, 12, START + 4_000L);

        RfqBestExecution r = f.record();
        assertThat(r.coverQuoteId()).isEqualTo(11L);
        assertThat(r.coverPrice()).isEqualTo(99_000L);
        assertThat(r.quotes()).extracting(QuoteLine::bidRank).containsExactly(2, 1, 3);
    }

    /// T-0314 (RQ-14): the dealer told it was the cover is the record's cover dealer, the notice and the
    /// record sharing one computation at the trade.
    @Test
    @DisplayName("the dealer told it was the cover is the records cover")
    void theDealerToldItWasTheCoverIsTheRecordsCover() {
        f.feedback = RfqDealerFeedback.COVER;
        f.engine();
        f.request(1, 1 /* sell */, START);
        f.quote(1, DEALER_A, 11, 99_000L, 0L, START + 1_000L);
        f.quote(1, DEALER_B, 12, 99_500L, 0L, START + 2_000L);
        f.quote(1, DEALER_C, 13, 98_000L, 0L, START + 3_000L);

        f.accept(1, 12, START + 4_000L);

        RfqBestExecution r = f.record();
        assertThat(f.journal.all().stream().filter(e -> e.eventType() == RfqEvent.DEALER_NOTICE
                        && e.status() == 4).toList())
                .singleElement()
                .satisfies(e -> assertThat(e.quoteId()).isEqualTo(r.coverQuoteId()));
        assertThat(r.coverQuoteId()).isEqualTo(11L);
    }

    @Test
    @DisplayName("a two-way request sold is covered by the best other bid, bought by the best other offer")
    void aTwoWayRequestsCoverAndStrategyRankAreOnTheSideTheRequesterTook() {
        f.engine();
        f.request(1, 2 /* two-way */, START);
        f.quote(1, DEALER_A, 11, 99_000L, 100_000L, START + 1_000L);
        f.quote(1, DEALER_B, 12, 99_500L, 100_500L, START + 2_000L);
        f.quote(1, DEALER_C, 13, 98_000L, 99_800L, START + 3_000L);

        // T-0312 (RQ-12): the requester sells, hitting B's bid.
        f.accept(1, 12, START + 4_000L, RfqCommand.RESPONSE_SIDE_SELL);

        RfqBestExecution r = f.record();
        assertThat(r.side()).as("the request's side: two-way").isEqualTo(2);
        assertThat(r.tradeSide()).isEqualTo(RfqBestExecutionView.TRADE_SIDE_SELL);
        assertThat(r.tradePrice()).isEqualTo(99_500L);
        assertThat(r.quotes()).extracting(QuoteLine::bidRank).containsExactly(2, 1, 3);
        assertThat(r.quotes()).extracting(QuoteLine::offerRank).containsExactly(2, 3, 1);
        assertThat(r.quotes()).extracting(QuoteLine::strategyRank).as("ranked on bids").containsExactly(2, 1, 3);
        assertThat(r.coverQuoteId()).isEqualTo(11L);
        assertThat(r.coverPrice()).isEqualTo(99_000L);
        assertThat(r.bidSize(0)).isEqualTo(QTY);
        assertThat(r.offerSize(0)).isEqualTo(QTY);
    }

    @Test
    @DisplayName("a two-way request bought is covered by the best other offer and ranked on offers")
    void aTwoWayRequestBoughtIsCoveredByTheBestOtherOffer() {
        f.engine();
        f.request(1, 2 /* two-way */, START);
        f.quote(1, DEALER_A, 11, 99_000L, 100_000L, START + 1_000L);
        f.quote(1, DEALER_B, 12, 99_500L, 100_500L, START + 2_000L);
        f.quote(1, DEALER_C, 13, 98_000L, 99_800L, START + 3_000L);

        f.accept(1, 13, START + 4_000L, RfqCommand.RESPONSE_SIDE_BUY);

        RfqBestExecution r = f.record();
        assertThat(r.tradeSide()).isEqualTo(RfqBestExecutionView.TRADE_SIDE_BUY);
        assertThat(r.tradePrice()).isEqualTo(99_800L);
        assertThat(r.quotes()).extracting(QuoteLine::strategyRank).as("ranked on offers").containsExactly(2, 3, 1);
        assertThat(r.coverQuoteId()).isEqualTo(11L);
        assertThat(r.coverPrice()).isEqualTo(100_000L);
    }

    @Test
    @DisplayName("without a trade there is no cover but the ranks still show the best and the pass is cancelled")
    void withoutATradeThereIsNoCoverButTheRanksStillShowTheBestAndThePassIsCancelled() {
        f.engine();
        f.request(1, 0, START);
        f.quote(1, DEALER_A, 11, 99_000L, 100_000L, START + 1_000L);
        f.quote(1, DEALER_B, 12, 99_500L, 99_900L, START + 2_000L);

        f.requesterPass(1, START + 3_000L);

        RfqBestExecution r = f.record();
        assertThat(r.outcome()).isEqualTo(RfqBestExecutionView.OUTCOME_CANCELLED);
        assertThat(r.endText()).isEqualTo("The requester passed");
        assertThat(r.endTimeMs()).isEqualTo(START + 3_000L);
        assertThat(r.coverPrice()).isZero();
        assertThat(r.coverQuoteId()).isZero();
        assertThat(r.tradeId()).isZero();
        assertThat(r.quotes()).extracting(QuoteLine::offerRank).containsExactly(2, 1);
        assertThat(r.quotes()).extracting(QuoteLine::strategyRank).containsExactly(2, 1);
        assertThat(r.quotes()).extracting(QuoteLine::end).containsOnly(RfqBestExecutionView.END_STANDING);
    }

    @Test
    @DisplayName("the dealers in invitation order with firms participants and responses and the counts")
    void theDealersInInvitationOrderWithFirmsParticipantsAndResponsesAndTheCounts() {
        f.engine();
        f.request(1, 0, START);
        f.quote(1, DEALER_A, 11, 99_000L, 100_000L, START + 1_000L);
        f.dealerPass(1, DEALER_B, START + 2_000L);
        f.quote(1, DEALER_C, 13, 99_000L, 100_100L, START + 3_000L);
        f.dealerPass(1, DEALER_C, START + 4_000L);

        f.accept(1, 11, START + 5_000L);

        RfqBestExecution r = f.record();
        assertThat(r.requesterParticipantId()).isEqualTo(REQUESTER_PARTICIPANT);
        assertThat(r.requesterFirmId()).isEqualTo(900);
        assertThat(r.requesterAccountId()).isEqualTo(7);
        assertThat(r.instrumentId()).isEqualTo(INSTRUMENT);
        assertThat(r.quantity()).isEqualTo(QTY);
        assertThat(r.quoteType()).isEqualTo(1);
        assertThat(r.selectionStrategy()).isEqualTo("BEST_PRICE");
        // ADR 065: the run starts at its start command (RfqRestartTest); this run logged none.
        assertThat(r.venueStartTimeMs()).isZero();
        assertThat(r.dealersAsked()).isEqualTo(3);
        assertThat(r.firmsAsked()).isEqualTo(2);
        assertThat(r.dealersQuoting()).isEqualTo(2);
        assertThat(r.dealersPassing()).isEqualTo(2);
        assertThat(r.dealersAnswering()).isEqualTo(3);
        // Invited firm by firm: X's first session, Y's, then X's second.
        assertThat(r.dealers()).extracting(RfqBestExecution.Dealer::participantId).containsExactly(21, 22, 23);
        assertThat(r.dealers()).extracting(RfqBestExecution.Dealer::firmId).containsExactly(FIRM_X, FIRM_Y, FIRM_X);
        assertThat(r.dealers()).extracting(RfqBestExecution.Dealer::quoted).containsExactly(true, false, true);
        assertThat(r.dealers()).extracting(RfqBestExecution.Dealer::passed).containsExactly(false, true, true);
        assertThat(r.dealers()).extracting(RfqBestExecution.Dealer::firstResponseTimeMs)
                .containsExactly(START + 1_000L, START + 2_000L, START + 3_000L);
        assertThat(quoteOf(r, 13).end()).isEqualTo(RfqBestExecutionView.END_PASSED);
        assertThat(quoteOf(r, 13).endedTimeMs()).isEqualTo(START + 4_000L);
        assertThat(quoteOf(r, 13).offerRank()).isZero();
        assertThat(quoteOf(r, 11).dealerParticipantId()).isEqualTo(21);
        assertThat(quoteOf(r, 11).dealerFirmId()).isEqualTo(FIRM_X);
        assertThat(r.coverPrice()).as("the passed quote is not standing").isZero();
    }

    @Test
    @DisplayName("a revision is a quote of its own that replaces the dealers previous listed in arrival order")
    void aRevisionIsAQuoteOfItsOwnThatReplacesTheDealersPreviousListedInArrivalOrder() {
        f.engine();
        f.request(1, 0, START);
        f.quote(1, DEALER_A, 11, 99_000L, 100_500L, START + 1_000L);
        f.quote(1, DEALER_B, 12, 99_000L, 100_200L, START + 2_000L);
        f.quote(1, DEALER_A, 14, 99_000L, 100_000L, START + 3_000L);

        f.requesterPass(1, START + 4_000L);

        RfqBestExecution r = f.record();
        assertThat(r.quotes()).extracting(QuoteLine::quoteId).containsExactly(11L, 12L, 14L);
        assertThat(quoteOf(r, 11).end()).isEqualTo(RfqBestExecutionView.END_REPLACED);
        assertThat(quoteOf(r, 11).endedTimeMs()).isEqualTo(START + 3_000L);
        assertThat(quoteOf(r, 11).offerRank()).isZero();
        assertThat(r.quotes()).extracting(QuoteLine::offerRank).containsExactly(0, 2, 1);
        assertThat(r.dealers().get(0).firstResponseTimeMs()).isEqualTo(START + 1_000L);
        assertThat(r.dealersQuoting()).isEqualTo(2);
    }

    @Test
    @DisplayName("each way a quote ends is recorded with its time")
    void eachWayAQuoteEndsIsRecordedWithItsTime() {
        f.engine();
        f.request(1, 0, START);
        f.quote(1, DEALER_A, 11, 99_000L, 100_000L, QTY, START + 4_000L, START + 1_000L);
        f.quote(1, DEALER_B, 12, 99_000L, 100_100L, START + 2_000L);
        f.quote(1, DEALER_C, 13, 99_000L, 100_200L, START + 2_500L);
        f.fire(2, START + 4_000L);               // A's quote expires by its timer
        f.dealerCancel(1, DEALER_B, 12, START + 5_000L);
        f.dealerDown(DEALER_C, START + 6_000L);  // the last quote gone: no dealer left, the RFQ ends

        RfqBestExecution r = f.record();
        assertThat(r.quotes()).extracting(QuoteLine::end).containsExactly(RfqBestExecutionView.END_EXPIRED,
                RfqBestExecutionView.END_WITHDRAWN_BY_DEALER, RfqBestExecutionView.END_DEALER_DISCONNECTED);
        assertThat(r.quotes()).extracting(QuoteLine::endedTimeMs)
                .containsExactly(START + 4_000L, START + 5_000L, START + 6_000L);
        assertThat(r.quotes()).extracting(QuoteLine::validUntilTimeMs).containsExactly(START + 4_000L, 0L, 0L);
        assertThat(r.outcome()).isEqualTo(RfqBestExecutionView.OUTCOME_EXPIRED);
        assertThat(r.endText()).isEqualTo("No quotes");
        assertThat(r.endTimeMs()).isEqualTo(START + 6_000L);
    }

    @Test
    @DisplayName("a quote past its valid until time whose timer has not fired is expired at it unranked and never the "
            + "cover")
    void aQuotePastItsValidUntilTimeWhoseTimerHasNotFiredIsExpiredAtItUnrankedAndNeverTheCover() {
        f.engine();
        f.request(1, 0, START);
        f.quote(1, DEALER_A, 11, 99_000L, 99_000L, QTY, START + 10_000L, START + 1_000L);
        f.quote(1, DEALER_B, 12, 99_000L, 100_000L, START + 2_000L);

        f.accept(1, 12, START + 20_000L);

        RfqBestExecution r = f.record();
        assertThat(quoteOf(r, 11).end()).isEqualTo(RfqBestExecutionView.END_EXPIRED);
        assertThat(quoteOf(r, 11).endedTimeMs()).isEqualTo(START + 10_000L);
        assertThat(quoteOf(r, 11).offerRank()).isZero();
        assertThat(quoteOf(r, 11).bidRank()).isZero();
        assertThat(quoteOf(r, 11).strategyRank()).isZero();
        assertThat(quoteOf(r, 12).offerRank()).isEqualTo(1);
        assertThat(quoteOf(r, 12).strategyRank()).as("the best standing quote is rank 1").isEqualTo(1);
        assertThat(r.coverQuoteId()).isZero();
        assertThat(r.coverPrice()).isZero();
    }

    @Test
    @DisplayName("each outcome with the text the requester was told")
    void eachOutcomeWithTheTextTheRequesterWasTold() {
        // No tradeable quote when quoting closes.
        f.engine();
        f.request(1, 0, START);
        f.closeQuoting();
        // The selection timeout.
        f.request(2, 0, CLOSE + 1_000L);
        f.quote(2, DEALER_A, 21, 99_000L, 100_000L, CLOSE + 2_000L);
        f.fire(1, CLOSE + 1_000L + WINDOW_SECONDS * 1000L);
        f.fire(3, CLOSE + 1_000L + WINDOW_SECONDS * 1000L + 60_000L);
        // The venue ends it.
        long third = CLOSE + 200_000L;
        f.request(3, 0, third);
        f.instrumentClosed(third + 1_000L);

        List<RfqBestExecution> records = f.records();
        assertThat(records).extracting(RfqBestExecution::rfqId).containsExactly(1L, 2L, 3L);
        assertThat(records).extracting(RfqBestExecution::outcome).containsExactly(
                RfqBestExecutionView.OUTCOME_EXPIRED, RfqBestExecutionView.OUTCOME_EXPIRED,
                RfqBestExecutionView.OUTCOME_ENDED_BY_VENUE);
        assertThat(records).extracting(RfqBestExecution::endText).containsExactly("No tradeable quotes received",
                "Selection timeout expired", "Instrument closed");
        assertThat(records.get(0).quotingClosedTimeMs()).isEqualTo(CLOSE);
        assertThat(records.get(0).endTimeMs()).isEqualTo(CLOSE);
        assertThat(records.get(1).quotingClosedTimeMs()).isEqualTo(CLOSE + 1_000L + WINDOW_SECONDS * 1000L);
        assertThat(records.get(1).endTimeMs()).isEqualTo(CLOSE + 1_000L + WINDOW_SECONDS * 1000L + 60_000L);
        assertThat(records.get(2).quotingClosedTimeMs()).isZero();
        assertThat(records.get(2).endTimeMs()).isEqualTo(third + 1_000L);
        assertThat(records.get(2).timeInCompetitionMs()).isEqualTo(1_000L);
    }

    @Test
    @DisplayName("sealed presentation is recorded and the acceptance after the close keeps the close")
    void sealedPresentationIsRecordedAndTheAcceptanceAfterTheCloseKeepsTheClose() {
        f.engine();
        f.engine.setSealedPresentation(instrument -> true);
        f.request(1, 0, START);
        f.quote(1, DEALER_A, 11, 99_000L, 100_000L, START + 1_000L);
        f.closeQuoting();

        f.accept(1, 11, CLOSE + 1_000L);

        RfqBestExecution r = f.record();
        assertThat(r.presentation()).isEqualTo(RfqBestExecutionView.PRESENTATION_SEALED);
        assertThat(r.quotingClosedTimeMs()).isEqualTo(CLOSE);
        assertThat(r.endTimeMs()).isEqualTo(CLOSE + 1_000L);
    }

    @Test
    @DisplayName("under best price and size the strategy rank puts the larger size first the price ranks by receipt")
    void underBestPriceAndSizeTheStrategyRankPutsTheLargerSizeFirstThePriceRanksByReceipt() {
        f.engine(new BestPriceAndSizeStrategy(), false, 1 /* DEALER_QUANTITY */);
        f.request(1, 0, START);
        f.quote(1, DEALER_A, 11, 99_000L, 100_000L, 50L, 0L, START + 1_000L);
        f.quote(1, DEALER_B, 12, 99_000L, 100_000L, 80L, 0L, START + 2_000L);
        f.quote(1, DEALER_C, 13, 99_000L, 100_500L, 90L, 0L, START + 3_000L);

        f.requesterPass(1, START + 4_000L);

        RfqBestExecution r = f.record();
        assertThat(r.quotes()).extracting(QuoteLine::offerRank).containsExactly(1, 2, 3);
        assertThat(r.quotes()).extracting(QuoteLine::strategyRank).containsExactly(2, 1, 3);
    }

    @Test
    @DisplayName("under weighted by size only the strategy rank follows the size")
    void underWeightedBySizeOnlyTheStrategyRankFollowsTheSize() {
        f.engine(new WeightedStrategy(0.0, 1.0), false, 1 /* DEALER_QUANTITY */);
        f.request(1, 0, START);
        f.quote(1, DEALER_A, 11, 99_000L, 100_000L, 50L, 0L, START + 1_000L);
        f.quote(1, DEALER_B, 12, 99_000L, 101_000L, 90L, 0L, START + 2_000L);
        f.quote(1, DEALER_C, 13, 99_000L, 102_000L, 70L, 0L, START + 3_000L);

        f.requesterPass(1, START + 4_000L);

        RfqBestExecution r = f.record();
        assertThat(r.quotes()).extracting(QuoteLine::offerRank).containsExactly(1, 2, 3);
        assertThat(r.quotes()).extracting(QuoteLine::strategyRank).containsExactly(3, 1, 2);
    }

    @Test
    @DisplayName("under best price equal prices keep their arrival order")
    void underBestPriceEqualPricesKeepTheirArrivalOrder() {
        f.engine(new BestPriceStrategy(), false, 0);
        f.request(1, 0, START);
        f.quote(1, DEALER_A, 11, 99_000L, 100_000L, START + 1_000L);
        f.quote(1, DEALER_B, 12, 99_000L, 100_000L, START + 1_000L);
        f.quote(1, DEALER_C, 13, 99_000L, 100_000L, START + 1_000L);

        f.requesterPass(1, START + 4_000L);

        RfqBestExecution r = f.record();
        assertThat(r.quotes()).extracting(QuoteLine::offerRank).containsExactly(1, 2, 3);
        assertThat(r.quotes()).extracting(QuoteLine::strategyRank).containsExactly(1, 2, 3);
    }

    @Test
    @DisplayName("auto best executes the best that passes risk the risk withdrawn quote is recorded and unranked")
    void autoBestExecutesTheBestThatPassesRiskTheRiskWithdrawnQuoteIsRecordedAndUnranked() {
        f.engine(new BestPriceStrategy(), true, 0);
        f.engine.setRiskCheck(new BlockDealer(DEALER_A), false);
        f.request(1, 0, START);
        f.quote(1, DEALER_A, 11, 99_000L, 99_500L, START + 1_000L);
        f.quote(1, DEALER_B, 12, 99_000L, 100_000L, START + 2_000L);
        f.quote(1, DEALER_C, 13, 99_000L, 100_200L, START + 3_000L);

        f.closeQuoting();

        RfqBestExecution r = f.record();
        assertThat(r.executionMode()).isEqualTo(RfqBestExecutionView.MODE_AUTO_BEST);
        assertThat(r.outcome()).isEqualTo(RfqBestExecutionView.OUTCOME_TRADED);
        assertThat(r.executedQuoteId()).isEqualTo(12L);
        assertThat(r.quotingClosedTimeMs()).isEqualTo(CLOSE);
        assertThat(r.endTimeMs()).isEqualTo(CLOSE);
        assertThat(quoteOf(r, 11).end()).isEqualTo(RfqBestExecutionView.END_WITHDRAWN_BY_VENUE);
        assertThat(quoteOf(r, 11).endedTimeMs()).isEqualTo(CLOSE);
        assertThat(r.quotes()).extracting(QuoteLine::offerRank).containsExactly(0, 1, 2);
        assertThat(r.quotes()).extracting(QuoteLine::strategyRank).containsExactly(0, 1, 2);
        assertThat(r.coverQuoteId()).isEqualTo(13L);
        assertThat(r.coverPrice()).isEqualTo(100_200L);
    }

    /// A risk check under which one dealer cannot trade.
    private static final class BlockDealer implements RfqRiskCheck {
        private final int blocked;
        private final List<Long> trades = new ArrayList<>();

        BlockDealer(final int blockedArg) {
            this.blocked = blockedArg;
        }

        @Override
        public int check(final int instrumentId, final int requesterId, final int requesterFirmId,
                         final int requesterAccountId, final int requesterSide, final int dealerId,
                         final int dealerAccountId, final long price, final long quantity) {
            return dealerId == blocked ? DEALER_BLOCKED : PASS;
        }

        @Override
        public String refusal() {
            return DEALER_BLOCKED_TEXT;
        }

        @Override
        public boolean dealerBlocked(final int dealerId, final int dealerAccountId) {
            return dealerId == blocked;
        }

        @Override
        public void executing(final long tradeId, final int instrumentId, final int requesterAccountId,
                              final int requesterSide, final int dealerAccountId, final long price,
                              final long quantity) {
            trades.add(tradeId);
        }
    }
}
