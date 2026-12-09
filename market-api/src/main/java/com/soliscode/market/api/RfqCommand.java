/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import org.jspecify.annotations.Nullable;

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

    /// ADR 065 (T-0310): the longest client id ([#clientId], [#quoteClientId]), in ASCII characters.
    int MAX_CLIENT_ID_LENGTH = 64;
    /// ADR 065 (T-0310): the longest CompID ([#compId], an instrument's listed dealers), in ASCII
    /// characters: the most the command log's encoding holds.
    int MAX_COMP_ID_LENGTH = 254;

    /// ADR 065: a [RfqCommandType#RISK_ANSWER]'s [#riskVerdict]: the trade may go ahead. The verdicts
    /// have [RfqRiskCheck]'s codes.
    int RISK_PASS = 0;
    /// ADR 065: the requester can't trade (a kill switch on it, or its firm suspended).
    int RISK_REQUESTER_BLOCKED = 1;
    /// ADR 065: the trade would break one of the requester's limits.
    int RISK_REQUESTER_LIMIT = 2;
    /// ADR 065: the dealer can't trade; the scope blocked in [#blockedScopeKind] and [#blockedScopeId].
    int RISK_DEALER_BLOCKED = 3;
    /// ADR 065: the trade would break one of the dealer's limits.
    int RISK_DEALER_LIMIT = 4;

    /// ADR 065: [#blockedScopeKind] when the answer names no scope.
    int BLOCKED_SCOPE_NONE = 0;
    /// ADR 065: the kill switch is on the dealer's session; [#blockedScopeId] is its RFQ participant
    /// number.
    int BLOCKED_SCOPE_PARTICIPANT = 1;
    /// ADR 065: the kill switch is on the dealer's firm, or the firm is suspended; [#blockedScopeId] is
    /// the firm.
    int BLOCKED_SCOPE_FIRM = 2;
    /// ADR 065: the kill switch is on the account the dealer's quote named; [#blockedScopeId] is the
    /// account.
    int BLOCKED_SCOPE_ACCOUNT = 3;

    /// ADR 066 (T-0614): a [RfqCommandType#RISK_ANSWER]'s [#riskLegs] bit for the requester's leg.
    int RISK_LEG_REQUESTER = 1;
    /// ADR 066: a [RfqCommandType#RISK_ANSWER]'s [#riskLegs] bit for the dealer's leg.
    int RISK_LEG_DEALER = 2;
    /// ADR 066: a [RfqCommandType#RISK_ANSWER] answering both legs (Topology A, or both legs on one gateway).
    int RISK_LEGS_BOTH = RISK_LEG_REQUESTER | RISK_LEG_DEALER;

    /// ADR 066 (T-0614): a [RfqCommandType#SESSIONS_CLEARED]'s mode ([#side]): the producer's sessions end
    /// with the disconnect rules (`market.rfq.restart.open-rfqs` END).
    int SESSIONS_CLEARED_END = 0;
    /// ADR 066: the producer's sessions are cleared without the disconnect rules; its RFQs go on (REBUILD).
    int SESSIONS_CLEARED_REBUILD = 1;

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

    /// RFQ session identity. ADR 067 (T-0617, section 6): on [RfqCommandType#EOD_CUT], the cut's venue command
    /// id ([VenueCommandIds]), 0 for none.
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

    /// T-0311 (RQ-11): on a QuoteRequest, the requesting session's firm (`market.firms[*].id`); ADR 065:
    /// on a SESSION_UP, the participant's firm. 0 for a session with no firm, or where not given.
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
    /// requester's on a QuoteRequest, the dealer's on a Quote, the participant's on a SESSION_UP (ADR 065);
    /// 0 when none, or unknown, or on any other command.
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

    /// ADR 065 (T-0310): the client's own id for this message, ASCII, at most [#MAX_CLIENT_ID_LENGTH]
    /// characters: the QuoteReqID (131) of a QuoteRequest, the dealer's QuoteID (117) of a Quote, the
    /// QuoteRespID (693) of a QuoteResponse, the QuoteStatusReqID (649) of a QuoteStatusRequest; empty
    /// when none. The engine checks and resolves it, and its context record echoes it.
    ///
    /// @return the client id, empty when none
    default CharSequence clientId() {
        return "";
    }

    /// ADR 065: the dealer's own QuoteID (117) that a QuoteCancel or a QuoteStatusRequest names, by
    /// which the engine finds the quote, ASCII, at most [#MAX_CLIENT_ID_LENGTH] characters; empty when
    /// the message names none (a venue quote id then travels in [#quoteId], as before).
    ///
    /// @return the dealer's quote id, empty when none
    default CharSequence quoteClientId() {
        return "";
    }

    /// ADR 065: on [RfqCommandType#SESSION_UP], the participant's CompID, ASCII, at most
    /// [#MAX_COMP_ID_LENGTH] characters; with it come its firm ([#firmId]), whether the firm deals
    /// ([#firmDeals]) and its account ([#accountId]). Empty on other commands.
    ///
    /// @return the CompID, empty when none
    default CharSequence compId() {
        return "";
    }

    /// ADR 065: on [RfqCommandType#SESSION_UP], whether the participant's firm is a dealer firm.
    ///
    /// @return `true` when the firm deals
    default boolean firmDeals() {
        return false;
    }

    /// ADR 065: on a single [RfqCommandType#QUOTE_REQUEST], the facts the gateway resolved for its
    /// instrument when it was sent; `null` on a list (each line has its own,
    /// [#lineInstrumentTerms]) and on every other command.
    ///
    /// @return the terms, or `null`
    default @Nullable RfqInstrumentTerms instrumentTerms() {
        return null;
    }

    /// ADR 065: the facts the gateway resolved for line `line`'s instrument; `null` when not given.
    ///
    /// @param line the line's index
    /// @return the terms, or `null`
    /// @throws IndexOutOfBoundsException when `line` is not below [#lineCount]
    default @Nullable RfqInstrumentTerms lineInstrumentTerms(final int line) {
        throw new IndexOutOfBoundsException("No line " + line);
    }

    /// ADR 065: on a [RfqCommandType#QUOTE_REQUEST], how many dealer firms it gives the facts of: each
    /// firm the request (or a line) names, and each firm of a dealer its instruments' dealer lists
    /// hold, once.
    ///
    /// @return the number of firms
    default int dealerFirmCount() {
        return 0;
    }

    /// ADR 065: the firm at `index`, from 0 to [#dealerFirmCount] less one.
    ///
    /// @param index the position among the firms
    /// @return the firm id
    /// @throws IndexOutOfBoundsException when `index` is not below [#dealerFirmCount]
    default int dealerFirmId(final int index) {
        throw new IndexOutOfBoundsException("No dealer firm " + index);
    }

    /// ADR 065: whether the firm at `index` is a dealer firm (it has a session that may quote).
    ///
    /// @param index the position among the firms
    /// @return `true` when it deals
    /// @throws IndexOutOfBoundsException when `index` is not below [#dealerFirmCount]
    default boolean dealerFirmDeals(final int index) {
        throw new IndexOutOfBoundsException("No dealer firm " + index);
    }

    /// ADR 065: whether the requester's firm may ask the firm at `index` (the dealer relationships).
    ///
    /// @param index the position among the firms
    /// @return `true` when it may be asked
    /// @throws IndexOutOfBoundsException when `index` is not below [#dealerFirmCount]
    default boolean dealerFirmMayBeAsked(final int index) {
        throw new IndexOutOfBoundsException("No dealer firm " + index);
    }

    /// ADR 065: on a [RfqCommandType#QUOTE_REQUEST], the requester's relationship policy: `false` when
    /// the venue has no relationships for its firm (it may ask every dealer firm), `true` when it may ask
    /// only the [#allowedDealerFirm]s, which may be none.
    ///
    /// @return `true` when restricted
    default boolean relationshipsRestricted() {
        return false;
    }

    /// ADR 065: how many dealer firms a restricted requester may ask.
    ///
    /// @return the number of firms
    default int allowedDealerFirmCount() {
        return 0;
    }

    /// ADR 065: the allowed dealer firm at `index`, from 0 to [#allowedDealerFirmCount] less one.
    ///
    /// @param index the position among the allowed firms
    /// @return the firm id
    /// @throws IndexOutOfBoundsException when `index` is not below [#allowedDealerFirmCount]
    default int allowedDealerFirm(final int index) {
        throw new IndexOutOfBoundsException("No allowed dealer firm " + index);
    }

    /// ADR 065: on a [RfqCommandType#RISK_ANSWER], the id of the check it answers
    /// ([RfqEvent#checkId]); 0 on every other command.
    ///
    /// @return the check id, or 0
    default long checkId() {
        return 0L;
    }

    /// ADR 065: on a [RfqCommandType#RISK_ANSWER], the verdict: [#RISK_PASS] or one of the other
    /// `RISK_` codes.
    ///
    /// @return the verdict
    default int riskVerdict() {
        return RISK_PASS;
    }

    /// ADR 065: on a refusing [RfqCommandType#RISK_ANSWER], the refusal's text; empty otherwise.
    ///
    /// @return the text
    default String riskText() {
        return "";
    }

    /// ADR 065: on a [#RISK_DEALER_BLOCKED] answer, what the kill switch names: one of the
    /// `BLOCKED_SCOPE_` codes; [#BLOCKED_SCOPE_NONE] otherwise.
    ///
    /// @return the scope's kind
    default int blockedScopeKind() {
        return BLOCKED_SCOPE_NONE;
    }

    /// ADR 065: the blocked scope's id, by [#blockedScopeKind]: an RFQ participant number, a firm or an
    /// account; 0 when none.
    ///
    /// @return the id, or 0
    default int blockedScopeId() {
        return 0;
    }

    /// ADR 066 (T-0614): on a [RfqCommandType#RISK_ANSWER], the legs it answers: [#RISK_LEG_REQUESTER],
    /// [#RISK_LEG_DEALER] or both ([#RISK_LEGS_BOTH], the default); 0 is read as both.
    ///
    /// @return the legs' bits
    default int riskLegs() {
        return RISK_LEGS_BOTH;
    }

    /// ADR 065: on the start command ([RfqCommandType#VENUE_RESTARTED]), the run's venue settings and
    /// restart mode; `null` on every other command.
    ///
    /// @return the settings, or `null`
    default @Nullable RfqRunSettings runSettings() {
        return null;
    }
}
