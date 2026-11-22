/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// T-0309 (RQ-9, Feature 011 design "The best-execution record"): an RFQ's competition, read field by
/// field: every quote with its times and ranks, the cover, the dealers asked and answering, and the
/// time in competition.
///
/// The RFQ engine's per-RFQ log implements it, so that journaling a record allocates nothing on the
/// RFQ consumer (constitution N-10); [RfqBestExecution], the immutable copy audit keeps and the admin
/// API exports, implements it too. Codes are the constants below; prices are fixed-point
/// ([PriceScale]); times are epoch milliseconds of the venue clock, 0 when not known.
///
/// Thread safety: the engine's log is read on the RFQ consumer only; [RfqBestExecution] is immutable.
public interface RfqBestExecutionView {

    /// Quotes were taken through the requester's acceptance.
    int MODE_EXPLICIT = 0;
    /// The venue executed against the best quote.
    int MODE_AUTO_BEST = 1;

    /// Quotes were shown to the requester when quoting closed.
    int PRESENTATION_SEALED = 0;
    /// Quotes were shown to the requester as they arrived.
    int PRESENTATION_LIVE = 1;

    /// The RFQ traded.
    int OUTCOME_TRADED = 0;
    /// It ended with no trade: no tradeable quote, or a timeout.
    int OUTCOME_EXPIRED = 1;
    /// The requester passed or cancelled.
    int OUTCOME_CANCELLED = 2;
    /// The venue ended it: the requester disconnected, or the instrument left continuous trading.
    int OUTCOME_ENDED_BY_VENUE = 3;
    /// A venue restart ended it.
    int OUTCOME_VENUE_RESTARTED = 4;

    /// T-0312: the RFQ did not trade (or the record was written before T-0312).
    int TRADE_SIDE_NONE = 0;
    /// T-0312: the requester bought.
    int TRADE_SIDE_BUY = 1;
    /// T-0312: the requester sold.
    int TRADE_SIDE_SELL = 2;

    /// The quote was live when competition ended.
    int END_STANDING = 0;
    /// The quote traded.
    int END_EXECUTED = 1;
    /// The dealer's next quote replaced it.
    int END_REPLACED = 2;
    /// The dealer withdrew it (QuoteCancel).
    int END_WITHDRAWN_BY_DEALER = 3;
    /// The venue withdrew it (risk, T-0308).
    int END_WITHDRAWN_BY_VENUE = 4;
    /// The dealer disconnected.
    int END_DEALER_DISCONNECTED = 5;
    /// Its ValidUntilTime passed.
    int END_EXPIRED = 6;
    /// The dealer passed after quoting.
    int END_PASSED = 7;

    /// The name of an outcome code.
    ///
    /// @param outcome the code
    /// @return its name
    static String outcomeName(final int outcome) {
        return switch (outcome) {
            case OUTCOME_TRADED -> "TRADED";
            case OUTCOME_EXPIRED -> "EXPIRED";
            case OUTCOME_CANCELLED -> "CANCELLED";
            case OUTCOME_ENDED_BY_VENUE -> "ENDED_BY_VENUE";
            case OUTCOME_VENUE_RESTARTED -> "VENUE_RESTARTED";
            default -> "UNKNOWN";
        };
    }

    /// T-0312: the name of a trade-side code (not the request's side, whose codes differ).
    ///
    /// @param tradeSide one of the `TRADE_SIDE_` codes
    /// @return `BUY`, `SELL` or `NONE`
    static String tradeSideName(final int tradeSide) {
        return switch (tradeSide) {
            case TRADE_SIDE_BUY -> "BUY";
            case TRADE_SIDE_SELL -> "SELL";
            default -> "NONE";
        };
    }

    /// T-0312: the trade-side code of the side an engine leg names (0 buy, 1 sell).
    ///
    /// @param engineSide 0 buy or 1 sell
    /// @return [#TRADE_SIDE_BUY] or [#TRADE_SIDE_SELL]
    static int tradeSideOf(final int engineSide) {
        return engineSide == 0 ? TRADE_SIDE_BUY : TRADE_SIDE_SELL;
    }

    /// The name of a quote's end code.
    ///
    /// @param end the code
    /// @return its name
    static String endName(final int end) {
        return switch (end) {
            case END_STANDING -> "STANDING";
            case END_EXECUTED -> "EXECUTED";
            case END_REPLACED -> "REPLACED";
            case END_WITHDRAWN_BY_DEALER -> "WITHDRAWN_BY_DEALER";
            case END_WITHDRAWN_BY_VENUE -> "WITHDRAWN_BY_VENUE";
            case END_DEALER_DISCONNECTED -> "DEALER_DISCONNECTED";
            case END_EXPIRED -> "EXPIRED";
            case END_PASSED -> "PASSED";
            default -> "UNKNOWN";
        };
    }

    /// When this run of the RFQ engine started: with [#rfqId], names the RFQ in every topology
    /// (without persistence RFQ ids start again in each run).
    ///
    /// @return the time
    long venueStartTimeMs();

    /// The venue's RFQ id.
    ///
    /// @return the id
    long rfqId();

    /// The instrument.
    ///
    /// @return the instrument id
    int instrumentId();

    /// The request's side: 0 buy, 1 sell, 2 two-way.
    ///
    /// @return the side
    int side();

    /// The quantity asked.
    ///
    /// @return the quantity
    long quantity();

    /// What the request asked for: 1 firm quotes only, 0 indicative ones allowed.
    ///
    /// @return the quote type
    int quoteType();

    /// The requester's participant id (ADR 048).
    ///
    /// @return the id, or 0
    int requesterParticipantId();

    /// The requester's firm.
    ///
    /// @return the firm id, or 0
    int requesterFirmId();

    /// The requester's account.
    ///
    /// @return the account id, or 0
    int requesterAccountId();

    /// [#MODE_EXPLICIT] or [#MODE_AUTO_BEST].
    ///
    /// @return the mode
    int executionMode();

    /// [#PRESENTATION_SEALED] or [#PRESENTATION_LIVE].
    ///
    /// @return the presentation
    int presentation();

    /// The venue's quote-selection strategy (`BEST_PRICE`, `BEST_PRICE_AND_SIZE`, `WEIGHTED`).
    ///
    /// @return the name, empty when not known
    String selectionStrategy();

    /// When the request was accepted.
    ///
    /// @return the time, or 0 when not known
    long openTimeMs();

    /// When quoting closed.
    ///
    /// @return the time, or 0 when it never did
    long quotingClosedTimeMs();

    /// When competition ended: the trade, or the end.
    ///
    /// @return the time
    long endTimeMs();

    /// The end less the open, or 0 when the open is not known.
    ///
    /// @return the duration in milliseconds
    long timeInCompetitionMs();

    /// The outcome: one of the `OUTCOME_` codes.
    ///
    /// @return the outcome
    int outcome();

    /// The Text the requester was told the RFQ ended with; empty for a trade.
    ///
    /// @return the text
    String endText();

    /// The trade's id.
    ///
    /// @return the id, or 0
    long tradeId();

    /// The quote that traded.
    ///
    /// @return the venue's quote id, or 0
    long executedQuoteId();

    /// The trade's price.
    ///
    /// @return the price, or 0
    long tradePrice();

    /// The trade's quantity.
    ///
    /// @return the quantity, or 0
    long tradeQuantity();

    /// T-0312 (RQ-12): the side the requester took in the trade, which on a two-way request it chose
    /// when it accepted: one of the `TRADE_SIDE_` codes, [#TRADE_SIDE_NONE] without a trade.
    ///
    /// @return the code
    int tradeSide();

    /// The cover: the best price, on the side the requester traded, of a standing quote other than
    /// the one executed.
    ///
    /// @return the price, or 0 when there is none
    long coverPrice();

    /// The quote the cover is.
    ///
    /// @return the venue's quote id, or 0
    long coverQuoteId();

    /// The dealer sessions invited.
    ///
    /// @return the count
    int dealersAsked();

    /// Their distinct firms (a session with no firm counts as one).
    ///
    /// @return the count
    int firmsAsked();

    /// The invited dealers that quoted or passed.
    ///
    /// @return the count
    int dealersAnswering();

    /// The invited dealers that quoted at least once.
    ///
    /// @return the count
    int dealersQuoting();

    /// The invited dealers that passed.
    ///
    /// @return the count
    int dealersPassing();

    /// Quotes left out because the history was full.
    ///
    /// @return the count
    int quotesNotListed();

    /// Whether the record lacks what the engine lost (a restart, a crash).
    ///
    /// @return `true` when incomplete
    boolean incomplete();

    /// The dealers listed, in invitation order.
    ///
    /// @return the count
    int dealerCount();

    /// A dealer's participant id.
    ///
    /// @param i the dealer's index
    /// @return the id, or 0
    int dealerParticipantId(int i);

    /// A dealer's firm.
    ///
    /// @param i the dealer's index
    /// @return the firm id, or 0
    int dealerFirmId(int i);

    /// Whether a dealer quoted.
    ///
    /// @param i the dealer's index
    /// @return `true` if it quoted at least once
    boolean dealerQuoted(int i);

    /// Whether a dealer passed.
    ///
    /// @param i the dealer's index
    /// @return `true` if it passed
    boolean dealerPassed(int i);

    /// When a dealer first quoted or passed.
    ///
    /// @param i the dealer's index
    /// @return the time, or 0
    long dealerFirstResponseTimeMs(int i);

    /// The quotes listed, in arrival order.
    ///
    /// @return the count
    int quoteCount();

    /// A quote's venue id.
    ///
    /// @param i the quote's index
    /// @return the id
    long quoteId(int i);

    /// A quote's dealer's participant id.
    ///
    /// @param i the quote's index
    /// @return the id, or 0
    int quoteDealerParticipantId(int i);

    /// A quote's dealer's firm.
    ///
    /// @param i the quote's index
    /// @return the firm id, or 0
    int quoteDealerFirmId(int i);

    /// A quote's QuoteType: 1 tradeable, 0 indicative.
    ///
    /// @param i the quote's index
    /// @return the type
    int quoteTypeOf(int i);

    /// A quote's bid.
    ///
    /// @param i the quote's index
    /// @return the price, or 0
    long bidPrice(int i);

    /// A quote's offer.
    ///
    /// @param i the quote's index
    /// @return the price, or 0
    long offerPrice(int i);

    /// A quote's size at the bid.
    ///
    /// @param i the quote's index
    /// @return the size, or 0
    long bidSize(int i);

    /// A quote's size at the offer.
    ///
    /// @param i the quote's index
    /// @return the size, or 0
    long offerSize(int i);

    /// A quote's ValidUntilTime.
    ///
    /// @param i the quote's index
    /// @return the time, or 0
    long validUntilTimeMs(int i);

    /// When the venue accepted the quote.
    ///
    /// @param i the quote's index
    /// @return the time
    long receivedTimeMs(int i);

    /// When the quote stopped standing.
    ///
    /// @param i the quote's index
    /// @return the time, or 0 when standing
    long endedTimeMs(int i);

    /// How a quote ended: one of the `END_` codes.
    ///
    /// @param i the quote's index
    /// @return the code
    int quoteEnd(int i);

    /// A standing quote's rank among bids, best (highest) first.
    ///
    /// @param i the quote's index
    /// @return the rank from 1, or 0
    int bidRank(int i);

    /// A standing quote's rank among offers, best (lowest) first.
    ///
    /// @param i the quote's index
    /// @return the rank from 1, or 0
    int offerRank(int i);

    /// A standing quote's rank under the venue's quote-selection strategy.
    ///
    /// @param i the quote's index
    /// @return the rank from 1, or 0
    int strategyRank(int i);
}
