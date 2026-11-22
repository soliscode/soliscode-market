/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// A command from the session layer to the RFQ engine.
///
/// Implementations may be flyweights backed by a buffer or standalone POJOs.
public interface RfqCommand {

    /// T-0357: on a [RfqCommandType#QUOTE_RESPONSE], the engine's code in [#side]: the requester hits or
    /// lifts the quote named.
    int RESPONSE_HIT = 0;
    /// T-0357: the requester counters the quote named.
    int RESPONSE_COUNTER = 1;
    /// T-0357 (Feature 011 design "Counters"): the countered dealer accepts the counter on its quote named,
    /// its Price (44) in [#bidPrice] (0 when none), its QuoteRespID's reference in [#requestRef].
    int RESPONSE_DEALER_ACCEPTS = 2;
    /// T-0357: the countered dealer declines the counter on its quote named.
    int RESPONSE_DEALER_DECLINES = 3;
    /// T-0357: the requester passes, ending the RFQ.
    int RESPONSE_PASS = 6;

    /// T-0312: [#responseSide] when the response names no side.
    int RESPONSE_SIDE_NONE = 0;
    /// T-0312: [#responseSide] Buy, FIX Side 1.
    int RESPONSE_SIDE_BUY = 1;
    /// T-0312: [#responseSide] Sell, FIX Side 2.
    int RESPONSE_SIDE_SELL = 2;

    /// Command type discriminator: an [RfqCommandType] wire value.
    ///
    /// @return the command type wire value
    int commandType();

    /// Session identity of the sender.
    ///
    /// @return the session ID
    int sessionId();

    /// Side: 0=Buy, 1=Sell, 2=TwoWay. T-0302: on a [RfqCommandType#QUOTE_RESPONSE] the engine's code
    /// instead ([#RESPONSE_HIT] and the others).
    ///
    /// @return the side value
    int side();

    /// Timer type: 1=WindowExpired, 2=QuoteExpired; 0 if not a timer command.
    ///
    /// @return the timer type, or 0
    int timerType();

    /// Quote type: 0xFF=NotSpecified, 0=Indicative, 1=Tradeable.
    ///
    /// @return the quote type
    int quoteType();

    /// RFQ session identity.
    ///
    /// @return the RFQ ID
    long rfqId();

    /// Quote identity (for Quote, QuoteCancel, QuoteResponse).
    ///
    /// @return the quote ID
    long quoteId();

    /// Integer instrument identifier.
    ///
    /// @return the instrument ID
    int instrumentId();

    /// Bid price; fixed-point x 10,000; 0 if not applicable.
    ///
    /// @return the bid price, or 0
    long bidPrice();

    /// Ask price; fixed-point x 10,000; 0 if not applicable.
    ///
    /// @return the ask price, or 0
    long askPrice();

    /// Bid quantity; 0 if not applicable.
    ///
    /// @return the bid quantity, or 0
    long bidQuantity();

    /// Ask quantity; 0 if not applicable.
    ///
    /// @return the ask quantity, or 0
    long askQuantity();

    /// Single-sided quantity for QuoteRequest; 0 if two-sided.
    ///
    /// @return the quantity, or 0
    long quantity();

    /// T-0303: an expiry, epoch milliseconds on the venue clock: the requester's ExpireTime (126) on
    /// a QuoteRequest, the dealer's ValidUntilTime (62) on a Quote; 0 when none.
    ///
    /// @return the expiry, or 0
    default long expireTimeMs() {
        return 0L;
    }

    /// T-0303: the id the RFQ engine knows the sending session by as a dealer, where it differs
    /// from [#sessionId] (a QuoteStatusRequest, a session going down or up); 0 when none.
    ///
    /// @return the dealer id, or 0
    default int dealerId() {
        return 0;
    }

    /// T-0303: the session layer's reference for a request the engine answers (a
    /// QuoteStatusRequest); echoed on the events that answer it.
    ///
    /// @return the reference, or 0
    default long requestRef() {
        return 0L;
    }

    /// T-0312 (RQ-12): on a requester's [RfqCommandType#QUOTE_RESPONSE] (a hit or a counter), the side it
    /// named in Side (54): [#RESPONSE_SIDE_BUY], [#RESPONSE_SIDE_SELL], or [#RESPONSE_SIDE_NONE] when it
    /// named none (a one-way request's hit may leave it out). A two-way request's side is chosen here.
    ///
    /// @return the side, FIX's Side values, 0 for none
    default int responseSide() {
        return RESPONSE_SIDE_NONE;
    }

    /// T-0363: the participant behind the sending session, the same on every logon of its CompID (a
    /// QuoteStatusRequest, a session going down); 0 when not known. A requester's session id is new
    /// at each logon, so what a disconnect ended is kept under this id. It is RFQ's own numbering of
    /// CompIDs, not the matching layer's participant id (ADR 023), which may not be wired.
    ///
    /// @return the participant id, or 0
    default int participantId() {
        return 0;
    }

    /// T-0311 (RQ-11): on a QuoteRequest, the requesting session's firm (`market.firms[*].id`); 0 for
    /// a session with no firm, or where not given.
    ///
    /// @return the firm id, or 0
    default int firmId() {
        return 0;
    }

    /// T-0311 (RQ-11): on a QuoteRequest, how many dealer firms it names (Parties, PartyRole 35), each
    /// once; 0 asks every eligible dealer.
    ///
    /// @return the number of named dealer firms
    default int namedDealerCount() {
        return 0;
    }

    /// T-0311 (RQ-11): the named dealer firm at `index`, from 0 to [#namedDealerCount] less one.
    ///
    /// @param index the position among the named firms
    /// @return the firm id
    /// @throws IndexOutOfBoundsException when `index` is not below [#namedDealerCount]
    default int namedDealer(final int index) {
        throw new IndexOutOfBoundsException("No named dealer " + index);
    }

    /// T-0307 (RQ-7, ADR 049): the sender's account, the venue's id for the Account (1) it sent: the
    /// requester's on a QuoteRequest, the dealer's on a Quote; 0 when none, or unknown, or on any
    /// other command.
    ///
    /// @return the account id, or 0
    default int accountId() {
        return 0;
    }

    /// T-0355 (RQ-21): on a QuoteRequest that is an RFQ list, its lines, 2 or more; 0 on a single
    /// request and on every other command. A list's [#rfqId] is the list's id, which no RFQ has; each
    /// line carries its own RFQ id. On a DEALER_PASS of several lines, the lines passed, each by its id
    /// alone ([#lineRfqId]).
    ///
    /// @return the number of lines, or 0
    default int lineCount() {
        return 0;
    }

    /// T-0355: the RFQ id of line `line` (0-based).
    ///
    /// @param line the line's index, from 0 to [#lineCount] less one
    /// @return the line's RFQ id
    /// @throws IndexOutOfBoundsException when `line` is not below [#lineCount]
    default long lineRfqId(final int line) {
        throw new IndexOutOfBoundsException("No line " + line);
    }

    /// T-0355: the instrument of line `line`.
    ///
    /// @param line the line's index
    /// @return the instrument id
    /// @throws IndexOutOfBoundsException when `line` is not below [#lineCount]
    default int lineInstrumentId(final int line) {
        throw new IndexOutOfBoundsException("No line " + line);
    }

    /// T-0355: the requester's side on line `line`: 0 buy, 1 sell, 2 two-way.
    ///
    /// @param line the line's index
    /// @return the side
    /// @throws IndexOutOfBoundsException when `line` is not below [#lineCount]
    default int lineSide(final int line) {
        throw new IndexOutOfBoundsException("No line " + line);
    }

    /// T-0355: the quantity of line `line`.
    ///
    /// @param line the line's index
    /// @return the quantity
    /// @throws IndexOutOfBoundsException when `line` is not below [#lineCount]
    default long lineQuantity(final int line) {
        throw new IndexOutOfBoundsException("No line " + line);
    }

    /// T-0355: the requester's ExpireTime (126) on line `line`, epoch milliseconds; 0 when none.
    ///
    /// @param line the line's index
    /// @return the expiry, or 0
    /// @throws IndexOutOfBoundsException when `line` is not below [#lineCount]
    default long lineExpireTimeMs(final int line) {
        throw new IndexOutOfBoundsException("No line " + line);
    }

    /// T-0355: the QuoteType asked for on line `line`, as [#quoteType].
    ///
    /// @param line the line's index
    /// @return the quote type
    /// @throws IndexOutOfBoundsException when `line` is not below [#lineCount]
    default int lineQuoteType(final int line) {
        throw new IndexOutOfBoundsException("No line " + line);
    }

    /// T-0379: line `line`'s place in the requester's QuoteRequest, counted from 1. A line the session
    /// layer refused is not in the command, so a line's number may be above its index + 1.
    ///
    /// @param line the line's index
    /// @return the line's number in the request
    /// @throws IndexOutOfBoundsException when `line` is not below [#lineCount]
    default int lineNumber(final int line) {
        if (line < 0 || line >= lineCount()) {
            throw new IndexOutOfBoundsException("No line " + line);
        }
        return line + 1;
    }

    /// T-0355: the account of line `line`, as [#accountId].
    ///
    /// @param line the line's index
    /// @return the account id, or 0
    /// @throws IndexOutOfBoundsException when `line` is not below [#lineCount]
    default int lineAccountId(final int line) {
        throw new IndexOutOfBoundsException("No line " + line);
    }

    /// T-0355: how many dealer firms line `line` names, each once; 0 asks every eligible dealer.
    ///
    /// @param line the line's index
    /// @return the number of named firms
    /// @throws IndexOutOfBoundsException when `line` is not below [#lineCount]
    default int lineNamedDealerCount(final int line) {
        throw new IndexOutOfBoundsException("No line " + line);
    }

    /// T-0355: the named dealer firm at `index` of line `line`.
    ///
    /// @param line the line's index
    /// @param index the position among the line's named firms
    /// @return the firm id
    /// @throws IndexOutOfBoundsException when either index is out of range
    default int lineNamedDealer(final int line, final int index) {
        throw new IndexOutOfBoundsException("No named dealer " + index + " on line " + line);
    }
}
