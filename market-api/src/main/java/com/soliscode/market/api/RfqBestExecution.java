/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.util.ArrayList;
import java.util.List;

import org.jspecify.annotations.Nullable;

/// T-0309 (RQ-9): an RFQ's best-execution record, immutable: what audit keeps and the admin API
/// exports ([RfqBestExecutionView] gives each field's meaning).
///
/// The client ids ([#venueRfqId], [#requesterCompId], [#quoteReqId], and each dealer's and quote's)
/// are `null` as the engine builds the record; audit fills them through [RfqClientIds]
/// ([#withClientIds]) and stores the filled copy.
///
/// @param venueStartTimeMs when this run of the RFQ engine started
/// @param rfqId the venue's RFQ id
/// @param instrumentId the instrument
/// @param side the request's side
/// @param quantity the quantity asked
/// @param quoteType 1 firm only, 0 indicative allowed
/// @param requesterParticipantId the requester's participant id
/// @param requesterFirmId the requester's firm
/// @param requesterAccountId the requester's account
/// @param executionMode the execution mode code
/// @param presentation the presentation code
/// @param selectionStrategy the venue's quote-selection strategy
/// @param openTimeMs when the request was accepted
/// @param quotingClosedTimeMs when quoting closed
/// @param endTimeMs when competition ended
/// @param timeInCompetitionMs the end less the open
/// @param outcome the outcome code
/// @param endText the Text the requester was told
/// @param tradeId the trade's id
/// @param executedQuoteId the quote that traded
/// @param tradePrice the trade's price
/// @param tradeQuantity the trade's quantity
/// @param tradeSide the side the requester took (T-0312), a `TRADE_SIDE_` code
/// @param coverPrice the cover
/// @param coverQuoteId the quote the cover is
/// @param dealersAsked the dealer sessions invited
/// @param firmsAsked their distinct firms
/// @param dealersAnswering the invited dealers that quoted or passed
/// @param dealersQuoting the invited dealers that quoted
/// @param dealersPassing the invited dealers that passed
/// @param quotesNotListed quotes left out by the cap
/// @param incomplete whether the record lacks what the engine lost
/// @param venueRfqId the RFQ id clients see (`R<n>`), or `null`
/// @param requesterCompId the requester's CompID, or `null`
/// @param quoteReqId the requester's QuoteReqID, or `null`
/// @param dealers the dealers, in invitation order
/// @param quotes the quotes, in arrival order
public record RfqBestExecution(long venueStartTimeMs, long rfqId, int instrumentId, int side, long quantity,
        int quoteType, int requesterParticipantId, int requesterFirmId, int requesterAccountId,
        int executionMode, int presentation, String selectionStrategy, long openTimeMs, long quotingClosedTimeMs,
        long endTimeMs, long timeInCompetitionMs, int outcome, String endText, long tradeId,
        long executedQuoteId, long tradePrice, long tradeQuantity, int tradeSide, long coverPrice, long coverQuoteId,
        int dealersAsked, int firmsAsked, int dealersAnswering, int dealersQuoting, int dealersPassing,
        int quotesNotListed, boolean incomplete, @Nullable String venueRfqId, @Nullable String requesterCompId,
        @Nullable String quoteReqId, List<Dealer> dealers, List<QuoteLine> quotes)
        implements RfqBestExecutionView {

    /// Copies the lists, so the record stays immutable.
    public RfqBestExecution {
        dealers = List.copyOf(dealers);
        quotes = List.copyOf(quotes);
    }

    /// The record before T-0312: no trade side ([#TRADE_SIDE_NONE]).
    ///
    /// @param venueStartTimeMsArg when this run of the RFQ engine started
    /// @param rfqIdArg the venue's RFQ id
    /// @param instrumentIdArg the instrument
    /// @param sideArg the request's side
    /// @param quantityArg the quantity asked
    /// @param quoteTypeArg 1 firm only, 0 indicative allowed
    /// @param requesterParticipantIdArg the requester's participant id
    /// @param requesterFirmIdArg the requester's firm
    /// @param requesterAccountIdArg the requester's account
    /// @param executionModeArg the execution mode code
    /// @param presentationArg the presentation code
    /// @param selectionStrategyArg the venue's quote-selection strategy
    /// @param openTimeMsArg when the request was accepted
    /// @param quotingClosedTimeMsArg when quoting closed
    /// @param endTimeMsArg when competition ended
    /// @param timeInCompetitionMsArg the end less the open
    /// @param outcomeArg the outcome code
    /// @param endTextArg the Text the requester was told
    /// @param tradeIdArg the trade's id
    /// @param executedQuoteIdArg the quote that traded
    /// @param tradePriceArg the trade's price
    /// @param tradeQuantityArg the trade's quantity
    /// @param coverPriceArg the cover
    /// @param coverQuoteIdArg the quote the cover is
    /// @param dealersAskedArg the dealer sessions invited
    /// @param firmsAskedArg their distinct firms
    /// @param dealersAnsweringArg the invited dealers that quoted or passed
    /// @param dealersQuotingArg the invited dealers that quoted
    /// @param dealersPassingArg the invited dealers that passed
    /// @param quotesNotListedArg quotes left out by the cap
    /// @param incompleteArg whether the record lacks what the engine lost
    /// @param venueRfqIdArg the RFQ id clients see, or `null`
    /// @param requesterCompIdArg the requester's CompID, or `null`
    /// @param quoteReqIdArg the requester's QuoteReqID, or `null`
    /// @param dealersArg the dealers, in invitation order
    /// @param quotesArg the quotes, in arrival order
    public RfqBestExecution(final long venueStartTimeMsArg, final long rfqIdArg, final int instrumentIdArg,
            final int sideArg, final long quantityArg, final int quoteTypeArg, final int requesterParticipantIdArg,
            final int requesterFirmIdArg, final int requesterAccountIdArg, final int executionModeArg,
            final int presentationArg, final String selectionStrategyArg, final long openTimeMsArg,
            final long quotingClosedTimeMsArg, final long endTimeMsArg, final long timeInCompetitionMsArg,
            final int outcomeArg, final String endTextArg, final long tradeIdArg, final long executedQuoteIdArg,
            final long tradePriceArg, final long tradeQuantityArg, final long coverPriceArg,
            final long coverQuoteIdArg, final int dealersAskedArg, final int firmsAskedArg,
            final int dealersAnsweringArg, final int dealersQuotingArg, final int dealersPassingArg,
            final int quotesNotListedArg, final boolean incompleteArg, final @Nullable String venueRfqIdArg,
            final @Nullable String requesterCompIdArg, final @Nullable String quoteReqIdArg,
            final List<Dealer> dealersArg, final List<QuoteLine> quotesArg) {
        this(venueStartTimeMsArg, rfqIdArg, instrumentIdArg, sideArg, quantityArg, quoteTypeArg,
                requesterParticipantIdArg, requesterFirmIdArg, requesterAccountIdArg, executionModeArg,
                presentationArg, selectionStrategyArg, openTimeMsArg, quotingClosedTimeMsArg, endTimeMsArg,
                timeInCompetitionMsArg, outcomeArg, endTextArg, tradeIdArg, executedQuoteIdArg, tradePriceArg,
                tradeQuantityArg, TRADE_SIDE_NONE, coverPriceArg, coverQuoteIdArg, dealersAskedArg, firmsAskedArg,
                dealersAnsweringArg, dealersQuotingArg, dealersPassingArg, quotesNotListedArg, incompleteArg,
                venueRfqIdArg, requesterCompIdArg, quoteReqIdArg, dealersArg, quotesArg);
    }

    /// A dealer invited to the RFQ.
    ///
    /// @param participantId its participant id, or 0
    /// @param firmId its firm, or 0
    /// @param quoted whether it quoted
    /// @param passed whether it passed
    /// @param firstResponseTimeMs when it first quoted or passed, or 0
    /// @param compId its CompID, or `null`
    public record Dealer(int participantId, int firmId, boolean quoted, boolean passed, long firstResponseTimeMs,
            @Nullable String compId) {

        /// This dealer with its CompID.
        ///
        /// @param id the CompID
        /// @return the copy
        public Dealer withCompId(final @Nullable String id) {
            return new Dealer(participantId, firmId, quoted, passed, firstResponseTimeMs, id);
        }
    }

    /// A quote the RFQ's dealers sent.
    ///
    /// @param quoteId the venue's quote id
    /// @param dealerParticipantId its dealer's participant id, or 0
    /// @param dealerFirmId its dealer's firm, or 0
    /// @param quoteType 1 tradeable, 0 indicative
    /// @param bidPrice the bid, or 0
    /// @param offerPrice the offer, or 0
    /// @param bidSize the size at the bid
    /// @param offerSize the size at the offer
    /// @param validUntilTimeMs its ValidUntilTime, or 0
    /// @param receivedTimeMs when the venue accepted it
    /// @param endedTimeMs when it stopped standing, or 0
    /// @param end how it ended (an `END_` code)
    /// @param bidRank its rank among bids, or 0
    /// @param offerRank its rank among offers, or 0
    /// @param strategyRank its rank under the strategy, or 0
    /// @param venueQuoteId the quote id clients see (`Q<n>`), or `null`
    /// @param dealerCompId its dealer's CompID, or `null`
    /// @param dealerQuoteId the dealer's own QuoteID, or `null`
    public record QuoteLine(long quoteId, int dealerParticipantId, int dealerFirmId, int quoteType, long bidPrice,
            long offerPrice, long bidSize, long offerSize, long validUntilTimeMs, long receivedTimeMs,
            long endedTimeMs, int end, int bidRank, int offerRank, int strategyRank, @Nullable String venueQuoteId,
            @Nullable String dealerCompId, @Nullable String dealerQuoteId) {
    }

    /// An immutable copy of a view.
    ///
    /// @param view the view
    /// @return the copy, client ids `null`
    public static RfqBestExecution copyOf(final RfqBestExecutionView view) {
        if (view instanceof RfqBestExecution record) {
            return record;
        }
        List<Dealer> dealers = new ArrayList<>(view.dealerCount());
        for (int i = 0; i < view.dealerCount(); i++) {
            dealers.add(new Dealer(view.dealerParticipantId(i), view.dealerFirmId(i), view.dealerQuoted(i),
                    view.dealerPassed(i), view.dealerFirstResponseTimeMs(i), null));
        }
        List<QuoteLine> quotes = new ArrayList<>(view.quoteCount());
        for (int i = 0; i < view.quoteCount(); i++) {
            quotes.add(new QuoteLine(view.quoteId(i), view.quoteDealerParticipantId(i), view.quoteDealerFirmId(i),
                    view.quoteTypeOf(i), view.bidPrice(i), view.offerPrice(i), view.bidSize(i), view.offerSize(i),
                    view.validUntilTimeMs(i), view.receivedTimeMs(i), view.endedTimeMs(i), view.quoteEnd(i),
                    view.bidRank(i), view.offerRank(i), view.strategyRank(i), null, null, null));
        }
        return new RfqBestExecution(view.venueStartTimeMs(), view.rfqId(), view.instrumentId(), view.side(),
                view.quantity(), view.quoteType(), view.requesterParticipantId(), view.requesterFirmId(),
                view.requesterAccountId(), view.executionMode(), view.presentation(), view.selectionStrategy(),
                view.openTimeMs(), view.quotingClosedTimeMs(), view.endTimeMs(), view.timeInCompetitionMs(),
                view.outcome(), view.endText(), view.tradeId(), view.executedQuoteId(), view.tradePrice(),
                view.tradeQuantity(), view.tradeSide(), view.coverPrice(), view.coverQuoteId(), view.dealersAsked(),
                view.firmsAsked(),
                view.dealersAnswering(), view.dealersQuoting(), view.dealersPassing(), view.quotesNotListed(),
                view.incomplete(), null, null, null, dealers, quotes);
    }

    /// This record with the ids clients know the RFQ, its dealers and its quotes by.
    ///
    /// @param ids the session layer's ids
    /// @return the filled copy; an id the session layer no longer knows stays `null`
    public RfqBestExecution withClientIds(final RfqClientIds ids) {
        List<Dealer> namedDealers = new ArrayList<>(dealers.size());
        for (final Dealer d : dealers) {
            namedDealers.add(d.withCompId(d.participantId() != 0 ? ids.compIdOf(d.participantId()) : null));
        }
        List<QuoteLine> namedQuotes = new ArrayList<>(quotes.size());
        for (final QuoteLine q : quotes) {
            namedQuotes.add(new QuoteLine(q.quoteId(), q.dealerParticipantId(), q.dealerFirmId(), q.quoteType(),
                    q.bidPrice(), q.offerPrice(), q.bidSize(), q.offerSize(), q.validUntilTimeMs(), q.receivedTimeMs(),
                    q.endedTimeMs(), q.end(), q.bidRank(), q.offerRank(), q.strategyRank(),
                    RfqClientIds.venueQuoteId(q.quoteId()), ids.dealerCompIdOfQuote(q.quoteId()),
                    ids.dealerQuoteId(q.quoteId())));
        }
        String requester = ids.requesterCompId(rfqId);
        if (requester == null && requesterParticipantId != 0) {
            requester = ids.compIdOf(requesterParticipantId);
        }
        return new RfqBestExecution(venueStartTimeMs, rfqId, instrumentId, side, quantity, quoteType,
                requesterParticipantId, requesterFirmId, requesterAccountId, executionMode, presentation,
                selectionStrategy, openTimeMs, quotingClosedTimeMs, endTimeMs, timeInCompetitionMs, outcome, endText,
                tradeId, executedQuoteId, tradePrice, tradeQuantity, tradeSide, coverPrice, coverQuoteId, dealersAsked,
                firmsAsked, dealersAnswering, dealersQuoting, dealersPassing, quotesNotListed, incomplete,
                RfqClientIds.venueRfqId(rfqId), requester, ids.quoteReqId(rfqId), namedDealers, namedQuotes);
    }

    @Override public int dealerCount() { return dealers.size(); }
    @Override public int dealerParticipantId(final int i) { return dealers.get(i).participantId(); }
    @Override public int dealerFirmId(final int i) { return dealers.get(i).firmId(); }
    @Override public boolean dealerQuoted(final int i) { return dealers.get(i).quoted(); }
    @Override public boolean dealerPassed(final int i) { return dealers.get(i).passed(); }
    @Override public long dealerFirstResponseTimeMs(final int i) { return dealers.get(i).firstResponseTimeMs(); }
    @Override public int quoteCount() { return quotes.size(); }
    @Override public long quoteId(final int i) { return quotes.get(i).quoteId(); }
    @Override public int quoteDealerParticipantId(final int i) { return quotes.get(i).dealerParticipantId(); }
    @Override public int quoteDealerFirmId(final int i) { return quotes.get(i).dealerFirmId(); }
    @Override public int quoteTypeOf(final int i) { return quotes.get(i).quoteType(); }
    @Override public long bidPrice(final int i) { return quotes.get(i).bidPrice(); }
    @Override public long offerPrice(final int i) { return quotes.get(i).offerPrice(); }
    @Override public long bidSize(final int i) { return quotes.get(i).bidSize(); }
    @Override public long offerSize(final int i) { return quotes.get(i).offerSize(); }
    @Override public long validUntilTimeMs(final int i) { return quotes.get(i).validUntilTimeMs(); }
    @Override public long receivedTimeMs(final int i) { return quotes.get(i).receivedTimeMs(); }
    @Override public long endedTimeMs(final int i) { return quotes.get(i).endedTimeMs(); }
    @Override public int quoteEnd(final int i) { return quotes.get(i).end(); }
    @Override public int bidRank(final int i) { return quotes.get(i).bidRank(); }
    @Override public int offerRank(final int i) { return quotes.get(i).offerRank(); }
    @Override public int strategyRank(final int i) { return quotes.get(i).strategyRank(); }
}
