/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.codec.sbe;

import java.util.ArrayList;
import java.util.List;

import com.soliscode.market.api.RfqBestExecution;
import com.soliscode.market.api.RfqBestExecutionView;
import com.soliscode.market.api.RfqEvent;

/// T-0309: best-execution records for the transport's tests, every field distinct, and a view the
/// engine's way: one object whose contents change under the journal.
public final class BestExecutionFixtures {

    private BestExecutionFixtures() {
    }

    /// A record of RFQ `rfqId` listing `dealers` dealers and `quotes` quotes.
    ///
    /// @param rfqId the RFQ
    /// @param dealers the dealers listed
    /// @param quotes the quotes listed
    /// @param endText the end's text
    /// @return the record, its client ids null
    public static RfqBestExecution record(final long rfqId, final int dealers, final int quotes,
            final String endText) {
        List<RfqBestExecution.Dealer> dealerList = new ArrayList<>();
        for (int i = 0; i < dealers; i++) {
            dealerList.add(new RfqBestExecution.Dealer(100 + i, 200 + i, i % 2 == 0, i % 3 == 0,
                    1_700_000_000_000L + i, null));
        }
        List<RfqBestExecution.QuoteLine> quoteList = new ArrayList<>();
        for (int i = 0; i < quotes; i++) {
            quoteList.add(new RfqBestExecution.QuoteLine(5_000L + i, 100 + i % Math.max(1, dealers),
                    200 + i % Math.max(1, dealers), i % 2, 99_000_000_000L - i, 101_000_000_000L + i, 1_000L + i,
                    2_000L + i, 1_700_000_060_000L + i, 1_700_000_001_000L + i,
                    i % 4 == 0 ? 0L : 1_700_000_002_000L + i, i % 8, i % 5, i % 7, i % 11, null, null, null));
        }
        return new RfqBestExecution(1_699_999_000_000L, rfqId, 9, 2, 25_000L, 1, 12, 7, 31,
                RfqBestExecutionView.MODE_AUTO_BEST, RfqBestExecutionView.PRESENTATION_LIVE, "BEST_PRICE_AND_SIZE",
                1_700_000_000_000L, 1_700_000_005_000L, 1_700_000_009_000L, 9_000L,
                RfqBestExecutionView.OUTCOME_TRADED, endText, 51L, 5_001L, 101_000_000_001L, 25_000L,
                RfqBestExecutionView.TRADE_SIDE_SELL, 101_000_000_002L, 5_002L, dealers, Math.max(1, dealers / 2),
                dealers - 1, dealers - 2, 3, 17, true,
                null, null, null, dealerList, quoteList);
    }

    /// A view over `base` whose RFQ id, end text and first quote's bid change under the reader, as the
    /// engine's reused log does.
    public static final class MutableView implements RfqBestExecutionView {
        private final RfqBestExecution base;
        private long rfqIdNow;
        private String endTextNow;
        private long firstBid;

        /// A view showing `baseArg`.
        ///
        /// @param baseArg what it shows until changed
        public MutableView(final RfqBestExecution baseArg) {
            this.base = baseArg;
            this.rfqIdNow = baseArg.rfqId();
            this.endTextNow = baseArg.endText();
            this.firstBid = baseArg.quoteCount() > 0 ? baseArg.bidPrice(0) : 0L;
        }

        /// Changes what the view shows, as the engine's next RFQ would.
        ///
        /// @param rfqId the new RFQ id
        /// @param endText the new end text
        /// @param bid the first quote's new bid
        public void change(final long rfqId, final String endText, final long bid) {
            this.rfqIdNow = rfqId;
            this.endTextNow = endText;
            this.firstBid = bid;
        }

        @Override public long venueStartTimeMs() { return base.venueStartTimeMs(); }
        @Override public long rfqId() { return rfqIdNow; }
        @Override public int instrumentId() { return base.instrumentId(); }
        @Override public int side() { return base.side(); }
        @Override public long quantity() { return base.quantity(); }
        @Override public int quoteType() { return base.quoteType(); }
        @Override public int requesterParticipantId() { return base.requesterParticipantId(); }
        @Override public int requesterFirmId() { return base.requesterFirmId(); }
        @Override public int requesterAccountId() { return base.requesterAccountId(); }
        @Override public int executionMode() { return base.executionMode(); }
        @Override public int presentation() { return base.presentation(); }
        @Override public String selectionStrategy() { return base.selectionStrategy(); }
        @Override public long openTimeMs() { return base.openTimeMs(); }
        @Override public long quotingClosedTimeMs() { return base.quotingClosedTimeMs(); }
        @Override public long endTimeMs() { return base.endTimeMs(); }
        @Override public long timeInCompetitionMs() { return base.timeInCompetitionMs(); }
        @Override public int outcome() { return base.outcome(); }
        @Override public String endText() { return endTextNow; }
        @Override public long tradeId() { return base.tradeId(); }
        @Override public long executedQuoteId() { return base.executedQuoteId(); }
        @Override public long tradePrice() { return base.tradePrice(); }
        @Override public long tradeQuantity() { return base.tradeQuantity(); }
        @Override public int tradeSide() { return base.tradeSide(); }
        @Override public long coverPrice() { return base.coverPrice(); }
        @Override public long coverQuoteId() { return base.coverQuoteId(); }
        @Override public int dealersAsked() { return base.dealersAsked(); }
        @Override public int firmsAsked() { return base.firmsAsked(); }
        @Override public int dealersAnswering() { return base.dealersAnswering(); }
        @Override public int dealersQuoting() { return base.dealersQuoting(); }
        @Override public int dealersPassing() { return base.dealersPassing(); }
        @Override public int quotesNotListed() { return base.quotesNotListed(); }
        @Override public boolean incomplete() { return base.incomplete(); }
        @Override public int dealerCount() { return base.dealerCount(); }
        @Override public int dealerParticipantId(final int i) { return base.dealerParticipantId(i); }
        @Override public int dealerFirmId(final int i) { return base.dealerFirmId(i); }
        @Override public boolean dealerQuoted(final int i) { return base.dealerQuoted(i); }
        @Override public boolean dealerPassed(final int i) { return base.dealerPassed(i); }
        @Override public long dealerFirstResponseTimeMs(final int i) { return base.dealerFirstResponseTimeMs(i); }
        @Override public int quoteCount() { return base.quoteCount(); }
        @Override public long quoteId(final int i) { return base.quoteId(i); }
        @Override public int quoteDealerParticipantId(final int i) { return base.quoteDealerParticipantId(i); }
        @Override public int quoteDealerFirmId(final int i) { return base.quoteDealerFirmId(i); }
        @Override public int quoteTypeOf(final int i) { return base.quoteTypeOf(i); }
        @Override public long bidPrice(final int i) { return i == 0 ? firstBid : base.bidPrice(i); }
        @Override public long offerPrice(final int i) { return base.offerPrice(i); }
        @Override public long bidSize(final int i) { return base.bidSize(i); }
        @Override public long offerSize(final int i) { return base.offerSize(i); }
        @Override public long validUntilTimeMs(final int i) { return base.validUntilTimeMs(i); }
        @Override public long receivedTimeMs(final int i) { return base.receivedTimeMs(i); }
        @Override public long endedTimeMs(final int i) { return base.endedTimeMs(i); }
        @Override public int quoteEnd(final int i) { return base.quoteEnd(i); }
        @Override public int bidRank(final int i) { return base.bidRank(i); }
        @Override public int offerRank(final int i) { return base.offerRank(i); }
        @Override public int strategyRank(final int i) { return base.strategyRank(i); }
    }

    /// The engine's way of publishing a record: one event object, its record the reused view.
    public static final class ReusedEvent implements RfqEvent {
        private final RfqBestExecutionView view;

        /// An event carrying `viewArg`.
        ///
        /// @param viewArg the record
        public ReusedEvent(final RfqBestExecutionView viewArg) {
            this.view = viewArg;
        }

        @Override public int eventType() { return BEST_EXECUTION; }
        @Override public int targetSessionId() { return 0; }
        @Override public int status() { return 0; }
        @Override public long rfqId() { return view.rfqId(); }
        @Override public long quoteId() { return 0L; }
        @Override public int instrumentId() { return view.instrumentId(); }
        @Override public int side() { return 0; }
        @Override public long price() { return 0L; }
        @Override public long quantity() { return 0L; }
        @Override public long transactTimeMs() { return view.endTimeMs(); }
        @Override public RfqBestExecutionView bestExecution() { return view; }
    }
}
