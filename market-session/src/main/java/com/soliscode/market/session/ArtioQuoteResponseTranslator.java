/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.RejectCause;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.session.ArtioFixDecoders.QuoteResponseAcceptor;

import uk.co.real_logic.artio.dictionary.LongDictionary;
import uk.co.real_logic.artio.otf.OtfParser;

/// T-0357: a `QuoteResponse` (35=AJ) translated for the order-entry acceptor: a requester's hit, counter
/// or pass (T-0301 to T-0355), or, on a counter, the countered dealer's answer (Feature 011 design
/// "Counters"). Part of [ArtioFixTranslator], whose RFQ id store, roles and validators it uses;
/// single-threaded like it.
final class ArtioQuoteResponseTranslator {

    /// T-0312 (RQ-12): the refusal of a hit or counter naming no side on a two-way request.
    static final String SIDE_REQUIRED = "Side (54) is required on a two-way request: 1 (Buy) or 2 (Sell)";

    /// T-0358: a hit's or counter's OrderQty (38) of 0 or less.
    static final String ORDER_QTY_NOT_ABOVE_ZERO = "OrderQty (38) must be above 0";
    private static final Logger LOG = LoggerFactory.getLogger(ArtioQuoteResponseTranslator.class);
    private static final int BUSINESS_REJECT_OTHER = 0;
    private static final int BUSINESS_REJECT_UNKNOWN_ID = 1;
    /// T-0351: BusinessRejectReason 5, Conditionally Required Field Missing.
    private static final int BUSINESS_REJECT_FIELD_MISSING = 5;
    private static final int BUSINESS_REJECT_NOT_AUTHORIZED = 6;
    private static final int QUOTE_RESP_HIT_LIFT = 1;
    private static final int QUOTE_RESP_COUNTER = 2;
    private static final int QUOTE_RESP_PASS = 6;
    private static final int QUOTE_STATUS_REJECTED = 5;

    private final ArtioFixTranslator translator;
    private final QuoteResponseAcceptor acceptor = new QuoteResponseAcceptor();
    private final OtfParser parser = new OtfParser(acceptor, new LongDictionary());
    /// T-0355: whether the RFQ [#respondedRfq] found is a list's line named by its own id, which only a
    /// pass may do. Set for each requester's response; single-threaded.
    private boolean lineNamed;

    /// Creates the translator part for `translatorArg`.
    ///
    /// @param translatorArg the order-entry translator
    ArtioQuoteResponseTranslator(final ArtioFixTranslator translatorArg) {
        this.translator = translatorArg;
    }

    /// [ArtioFixTranslator#translateQuoteResponse(DirectBuffer, int, int, int, int, int,
    /// SessionRateLimitContext, ArtioFixTranslator.RejectionCallback)].
    ///
    /// @param buffer body buffer
    /// @param offset start offset
    /// @param length body length
    /// @param sessionId session identifier
    /// @param dealerId the id the RFQ engine knows the session by as a dealer
    /// @param firmId the session's firm, 0 for none
    /// @param rateLimitCtx the session's rate-limit state, or `null`
    /// @param rejectCallback rejection callback
    /// @return a populated command, or `null` if rejected
    @Nullable RfqCommand translate(final DirectBuffer buffer, final int offset, final int length,
            final int sessionId, final int dealerId, final int firmId,
            final @Nullable SessionRateLimitContext rateLimitCtx,
            final ArtioFixTranslator.RejectionCallback rejectCallback) {
        try {
            acceptor.reset();
            parser.onMessage(buffer, offset, length);
            QuoteResponseAcceptor a = acceptor;
            String quoteRespId = a.quoteRespId();

            // T-0357: a dealer's answer to a counter on its own quote ([#translateDealerAnswer]).
            if (isDealerAnswer(a, sessionId)) {
                return translateDealerAnswer(a, sessionId, dealerId, firmId, rateLimitCtx, rejectCallback);
            }

            if (!translator.rfqRole(sessionId).mayRequest()) {
                refuseDealerSession(a, quoteRespId, rejectCallback);
                return null;
            }
            String namedQuoteId = a.quoteIdSet ? a.quoteId() : "";
            RfqIds.Rfq rfq = respondedRfq(a, sessionId, namedQuoteId, rejectCallback);
            if (rfq == null || responseRefused(a, rfq, sessionId, firmId, namedQuoteId, rejectCallback)) {
                return null;
            }
            long quoteId = respondedQuoteId(rfq, namedQuoteId, quoteRespId, rejectCallback);
            if (quoteId < 0) {
                return null;
            }

            if (translator.preTradeValidator().rateLimitStep("AJ", rateLimitCtx) != null) {
                return null; // throttled (Feature 027): its reply is the session layer's
            }
            // Claimed last, so that a refused response does not use up its id.
            if (!quoteRespId.isEmpty() && !claimQuoteRespId(sessionId, quoteRespId, rfq.rfqId())) {
                translator.rejectWithCause(rejectCallback, 0, RejectCause.DUPLICATE_CLORDID,
                        "QuoteRespID " + quoteRespId + " has already been used");
                return null;
            }
            return requesterCommand(a, sessionId, rfq, quoteId);
        } catch (final Exception e) {
            LOG.error("Failed to translate QuoteResponse", e);
            rejectCallback.rejectOrder(0, "Internal error");
            return null;
        }
    }

    /// T-0357: refuses a QuoteResponse from a session that may not request. A dealer answers a counter on
    /// its own quote; a QuoteID naming none of its quotes is unknown to it, unless it is a venue QuoteID,
    /// which only a requester may answer.
    private static void refuseDealerSession(final QuoteResponseAcceptor a, final String quoteRespId,
            final ArtioFixTranslator.RejectionCallback rejectCallback) {
        if (a.quoteIdSet && !isVenueQuoteId(a.quoteId())) {
            rejectCallback.rejectBusiness(BUSINESS_REJECT_UNKNOWN_ID, quoteRespId,
                    "Unknown QuoteID: " + a.quoteId() + " (no quote of this dealer's)");
        } else {
            rejectCallback.rejectBusiness(BUSINESS_REJECT_NOT_AUTHORIZED, quoteRespId,
                    "Session may not respond to quotes (its RFQ role is DEALER)");
        }
    }

    /// The session's own RFQ a requester's QuoteResponse names: by a list's QuoteReqID and the QuoteID
    /// naming the line, by its QuoteReqID, or (T-0351) by the venue QuoteID alone. Sets [#lineNamed].
    ///
    /// @return the RFQ, or `null` when the response was refused
    private RfqIds.@Nullable Rfq respondedRfq(final QuoteResponseAcceptor a, final int sessionId,
            final String namedQuoteId, final ArtioFixTranslator.RejectionCallback rejectCallback) {
        lineNamed = false;
        String quoteReqId = a.quoteReqId();
        String quoteRespId = a.quoteRespId();
        RfqIds.RfqList list = quoteReqId.isEmpty() ? null : translator.rfqIds().requesterList(sessionId, quoteReqId);
        if (list != null) {
            return respondedLine(list, sessionId, namedQuoteId, quoteRespId, rejectCallback);
        }
        RfqIds.Rfq rfq;
        if (!quoteReqId.isEmpty()) {
            rfq = translator.rfqIds().requesterRfq(sessionId, quoteReqId);
            if (rfq == null) {
                rejectCallback.rejectBusiness(BUSINESS_REJECT_UNKNOWN_ID, quoteRespId,
                        "Unknown QuoteReqID: " + quoteReqId);
            }
            return rfq;
        }
        if (namedQuoteId.isEmpty()) {
            rejectCallback.rejectBusiness(BUSINESS_REJECT_FIELD_MISSING, quoteRespId,
                    "QuoteID (117) is required: it names the quote responded to");
            return null;
        }
        rfq = translator.requesterRfqOf(sessionId, namedQuoteId);
        if (rfq == null) {
            // A quote on another session's RFQ is answered as unknown: it names nothing to this one.
            rejectCallback.rejectBusiness(BUSINESS_REJECT_UNKNOWN_ID, quoteRespId,
                    "Unknown QuoteID: " + namedQuoteId);
        }
        return rfq;
    }

    /// T-0355: a list's QuoteReqID names several RFQs: the QuoteID names the line's, by a quote on it or
    /// by the line's own id (which only a pass may do: [#lineNamed]).
    ///
    /// @return the line's RFQ, or `null` when the response was refused
    private RfqIds.@Nullable Rfq respondedLine(final RfqIds.RfqList list, final int sessionId,
            final String namedQuoteId, final String quoteRespId,
            final ArtioFixTranslator.RejectionCallback rejectCallback) {
        RfqIds.Rfq rfq = namedQuoteId.isEmpty() ? null : translator.requesterRfqOf(sessionId, namedQuoteId);
        if (rfq == null) {
            rfq = translator.rfqLists().lineNamed(list, namedQuoteId);
            lineNamed = rfq != null;
        }
        if (namedQuoteId.isEmpty()) {
            rejectCallback.rejectBusiness(BUSINESS_REJECT_FIELD_MISSING, quoteRespId,
                    "QuoteID (117) is required for a list");
            return null;
        }
        if (rfq == null || rfq.listId() != list.listId()) {
            rejectCallback.rejectBusiness(BUSINESS_REJECT_UNKNOWN_ID, quoteRespId,
                    "Unknown QuoteID: " + namedQuoteId);
            return null;
        }
        return rfq;
    }

    /// A requester's response checked as an order is: its values held exactly and within the
    /// instrument's limits (T-0288), its QuoteRespType one a requester sends (T-0302), and the trade it
    /// asks for ([#tradeRefused]).
    ///
    /// @return `true` when the response was refused
    private boolean responseRefused(final QuoteResponseAcceptor a, final RfqIds.Rfq rfq, final int sessionId,
            final int firmId, final String namedQuoteId, final ArtioFixTranslator.RejectionCallback rejectCallback) {
        // T-0288: as on a Quote; a QuoteResponse becomes an order, so it is refused as one.
        if (a.inexact != null) {
            translator.rejectWithCause(rejectCallback, 0,
                    a.inexactTooLarge ? RejectCause.EXCEEDS_LIMIT : RejectCause.VALIDATION_FAILED, a.inexact);
            return true;
        }
        String priceRefusal = translator.rfqPriceRefusal(rfq.instrumentId(), a.bidPx, a.offerPx);
        if (priceRefusal != null) {
            translator.rejectWithCause(rejectCallback, 0, ValidationCauses.infer(priceRefusal), priceRefusal);
            return true;
        }
        return responseTypeRefused(a, namedQuoteId, rejectCallback)
                || tradeRefused(a, rfq, sessionId, firmId, rejectCallback);
    }

    /// T-0302 (Feature 011 Rule TE-9): a requester hits/lifts (1), counters (2) or passes (6). Any other
    /// QuoteRespType, or none, is refused: it is never taken as a hit. A line's id names no quote to hit
    /// or counter: only a pass ends a line by it.
    ///
    /// @return `true` when the response was refused
    private boolean responseTypeRefused(final QuoteResponseAcceptor a, final String namedQuoteId,
            final ArtioFixTranslator.RejectionCallback rejectCallback) {
        String quoteRespId = a.quoteRespId();
        if (!a.quoteRespTypeSet) {
            rejectCallback.rejectBusiness(BUSINESS_REJECT_OTHER, quoteRespId, "QuoteRespType (694) is required");
            return true;
        }
        int quoteRespType = a.quoteRespType;
        if (quoteRespType != QUOTE_RESP_HIT_LIFT && quoteRespType != QUOTE_RESP_COUNTER
                && quoteRespType != QUOTE_RESP_PASS) {
            rejectCallback.rejectBusiness(BUSINESS_REJECT_OTHER, quoteRespId,
                    "QuoteRespType " + quoteRespType + " is not supported from a requester (1, 2 or 6)");
            return true;
        }
        if (lineNamed && quoteRespType != QUOTE_RESP_PASS) {
            rejectCallback.rejectBusiness(BUSINESS_REJECT_UNKNOWN_ID, quoteRespId,
                    "Unknown QuoteID: " + namedQuoteId);
            return true;
        }
        return false;
    }

    /// The trade a hit or counter asks for: a counter allowed (T-0357), the side named (T-0312), the size
    /// above 0 (T-0358), and the requester not killed or suspended (T-0308).
    ///
    /// @return `true` when the response was refused
    private boolean tradeRefused(final QuoteResponseAcceptor a, final RfqIds.Rfq rfq, final int sessionId,
            final int firmId, final ArtioFixTranslator.RejectionCallback rejectCallback) {
        String quoteRespId = a.quoteRespId();
        int quoteRespType = a.quoteRespType;
        if (quoteRespType == QUOTE_RESP_COUNTER && refuseCounter(a, rfq, rejectCallback)) {
            return true; // T-0357: refused (Rule NEG-0, its price or side)
        }
        // T-0312 (RQ-12): a hit names its side on a two-way request, and the request's on a one-way one.
        if (quoteRespType == QUOTE_RESP_HIT_LIFT && refuseSide(a, rfq.side(), quoteRespId, rejectCallback)) {
            return true;
        }
        // T-0358 (design "Partial sizes"): a hit's or counter's OrderQty is the size it trades; 0 or less is
        // refused, not taken as absent.
        if (quoteRespType != QUOTE_RESP_PASS && a.orderQtySet && a.orderQty <= 0) {
            rejectCallback.rejectBusiness(BUSINESS_REJECT_OTHER, quoteRespId, ORDER_QTY_NOT_ABOVE_ZERO);
            return true;
        }
        // T-0308 (Rule RK-2): a requester killed or suspended may not accept (the engine checks its account).
        String blocked = quoteRespType == QUOTE_RESP_HIT_LIFT
                ? translator.preTradeValidator().validateRfqParty(sessionId, firmId, 0) : null;
        if (blocked != null) {
            translator.rejectWithCause(rejectCallback, 0, ValidationCauses.infer(blocked), blocked);
            return true;
        }
        return false;
    }

    /// The venue's id for the quote a requester's response names; 0 when it names none or names a line.
    ///
    /// @return the quote id, 0, or -1 when the response was refused
    private long respondedQuoteId(final RfqIds.Rfq rfq, final String namedQuoteId, final String quoteRespId,
            final ArtioFixTranslator.RejectionCallback rejectCallback) {
        if (namedQuoteId.isEmpty() || lineNamed) {
            return 0L;
        }
        RfqIds.Quote quote = translator.rfqIds().requesterQuote(rfq.rfqId(), namedQuoteId);
        if (quote == null) {
            // api-contracts "RFQ over FIX 4.4", Refusals: an id the venue does not know is 380=1.
            rejectCallback.rejectBusiness(BUSINESS_REJECT_UNKNOWN_ID, quoteRespId,
                    "Unknown QuoteID: " + namedQuoteId);
            return -1L;
        }
        return quote.quoteId();
    }

    /// T-0301: claims a QuoteRespID for the session (one id space with its ClOrdIDs and QuoteIDs).
    ///
    /// @return `false` when the id has been used already
    private boolean claimQuoteRespId(final int sessionId, final String quoteRespId, final long rfqId) {
        return !translator.isClOrdIdUsed(quoteRespId)
                && translator.rfqIds().claimQuoteRespId(sessionId, translator.participant(sessionId), quoteRespId,
                        rfqId);
    }

    /// The command for a requester's response that passed every check.
    private RfqCommand requesterCommand(final QuoteResponseAcceptor a, final int sessionId, final RfqIds.Rfq rfq,
            final long quoteId) {
        int quoteRespType = a.quoteRespType;
        String quoteRespId = a.quoteRespId();
        boolean counter = quoteRespType == QUOTE_RESP_COUNTER;
        boolean pass = quoteRespType == QUOTE_RESP_PASS;
        // The engine's codes: 0 hit/lift, 1 counter, 6 pass.
        int engineSide = pass ? QUOTE_RESP_PASS : counter ? 1 : 0;
        // T-0303: the fill or the refusal that answers a hit echoes its own QuoteRespID; T-0357: and every
        // report about a counter, the fill the dealer's accept makes and a re-quote shown.
        long responseRef = !pass && !quoteRespId.isEmpty()
                ? translator.rfqIds().registerResponse(quoteRespId) : 0L;

        int tradeSide = tradeSide(a, rfq.side());
        MutableRfqCommand cmd = new MutableRfqCommand();
        cmd.commandType(4)
                .sessionId(sessionId)
                .participantId(translator.rfqIds().participantId(translator.participant(sessionId)))
                .rfqId(rfq.rfqId())
                .instrumentId(rfq.instrumentId())
                .quoteId(quoteId)
                .side(engineSide)
                .bidPrice(responseBid(a, counter, tradeSide))
                .askPrice(responseOffer(a, counter, tradeSide))
                .quantity(a.orderQtySet ? a.orderQty : 0L)
                // T-0312: the side the hit or counter named (FIX's 1 or 2), checked above; 0 when none.
                .responseSide(!pass && a.sideSet ? a.side : RfqCommand.RESPONSE_SIDE_NONE)
                .requestRef(responseRef);
        return cmd;
    }

    /// The bid a requester's response carries: a counter's price on a sell, else BidPx as sent (0 when not).
    private static long responseBid(final QuoteResponseAcceptor a, final boolean counter, final int tradeSide) {
        if (counter) {
            return counterBid(a, tradeSide);
        }
        return a.bidPxSet ? a.bidPx : 0L;
    }

    /// The offer a requester's response carries: a counter's price on a buy, else OfferPx as sent (0 when not).
    private static long responseOffer(final QuoteResponseAcceptor a, final boolean counter, final int tradeSide) {
        if (counter) {
            return counterOffer(a, tradeSide);
        }
        return a.offerPxSet ? a.offerPx : 0L;
    }

    /// T-0357: whether `id` has the form of a venue QuoteID, `Q` and digits, which only a requester names.
    private static boolean isVenueQuoteId(final String id) {
        if (id.length() < 2 || id.charAt(0) != 'Q') {
            return false;
        }
        for (int i = 1; i < id.length(); i++) {
            if (!Character.isDigit(id.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    /// T-0357: whether the QuoteResponse is a dealer's answer: its QuoteID one of the session's own quotes
    /// as a dealer, and no QuoteReqID of the session's own as a requester to say otherwise.
    private boolean isDealerAnswer(final QuoteResponseAcceptor a, final int sessionId) {
        if (!a.quoteIdSet || !translator.rfqRole(sessionId).mayQuote()
                || translator.rfqIds().dealerQuote(translator.participant(sessionId), a.quoteId()) == null) {
            return false;
        }
        String quoteReqId = a.quoteReqId();
        return quoteReqId.isEmpty() || (translator.rfqIds().requesterRfq(sessionId, quoteReqId) == null
                && translator.rfqIds().requesterList(sessionId, quoteReqId) == null);
    }

    /// T-0357 (design "Counters"): a dealer's answer to a counter on its own quote: QuoteResponse 1
    /// (Hit/Lift) accepts, 6 (Pass) declines. A QuoteReqID, if sent, must be the RFQ's as the dealer knows
    /// it; without one, a QuoteID that also names a quote the session was shown on its own RFQ is refused,
    /// since either reading would act on a different RFQ. An accept is a trade: a dealer killed or
    /// suspended is refused (Rule RK-2), by QuoteStatusReport 5 about its quote, as every refusal of its
    /// answer is.
    private @Nullable RfqCommand translateDealerAnswer(final QuoteResponseAcceptor a, final int sessionId,
            final int dealerId, final int firmId, final @Nullable SessionRateLimitContext rateLimitCtx,
            final ArtioFixTranslator.RejectionCallback rejectCallback) {
        RfqIds ids = translator.rfqIds();
        String participant = translator.participant(sessionId);
        RfqIds.Quote own = ids.dealerQuote(participant, a.quoteId());
        String quoteRespId = a.quoteRespId();
        if (own == null) {
            return null; // isDealerAnswer found it: not reached
        }
        String quoteReqId = ids.dealerQuoteReqId(own.rfqId());
        if (!dealerAnswerNamesItsRfq(a, sessionId, own, quoteReqId, rejectCallback)
                || dealerAnswerRefused(a, sessionId, firmId, quoteReqId, own.dealerQuoteId(), rejectCallback)) {
            return null;
        }
        if (translator.throttled("AJ", rateLimitCtx)) {
            return null; // throttled (Feature 027): its reply is the session layer's
        }
        if (!quoteRespId.isEmpty() && !claimQuoteRespId(sessionId, quoteRespId, own.rfqId())) {
            rejectCallback.rejectQuote(quoteReqId, own.dealerQuoteId(), QUOTE_STATUS_REJECTED,
                    "QuoteRespID " + quoteRespId + " has already been used");
            return null;
        }
        return dealerCommand(a, dealerId, participant, own);
    }

    /// The command for a dealer's answer that passed every check.
    private RfqCommand dealerCommand(final QuoteResponseAcceptor a, final int dealerId, final String participant,
            final RfqIds.Quote own) {
        RfqIds ids = translator.rfqIds();
        String quoteRespId = a.quoteRespId();
        boolean accept = a.quoteRespType == QUOTE_RESP_HIT_LIFT;
        long responseRef = accept && !quoteRespId.isEmpty() ? ids.registerResponse(quoteRespId) : 0L;
        RfqIds.Rfq rfq = ids.rfq(own.rfqId());
        MutableRfqCommand cmd = new MutableRfqCommand();
        cmd.commandType(4)
                .sessionId(dealerId).participantId(ids.participantId(participant))
                .rfqId(own.rfqId())
                .instrumentId(rfq != null ? rfq.instrumentId() : 0)
                .quoteId(own.quoteId())
                .side(accept ? RfqCommand.RESPONSE_DEALER_ACCEPTS : RfqCommand.RESPONSE_DEALER_DECLINES)
                .bidPrice(accept && a.priceSet ? a.price : 0L)
                .requestRef(responseRef);
        return cmd;
    }

    /// A dealer's answer's QuoteReqID, if sent, is the RFQ's as the dealer knows it (or the venue's id
    /// for it); without one, a QuoteID that also names a quote the session was shown on its own RFQ is
    /// refused, since either reading would act on a different RFQ.
    ///
    /// @return `false` when the answer was refused
    private boolean dealerAnswerNamesItsRfq(final QuoteResponseAcceptor a, final int sessionId,
            final RfqIds.Quote own, final String quoteReqId,
            final ArtioFixTranslator.RejectionCallback rejectCallback) {
        String sentQuoteReqId = a.quoteReqId();
        String quoteRespId = a.quoteRespId();
        if (!sentQuoteReqId.isEmpty()) {
            if (!sentQuoteReqId.equals(quoteReqId) && !sentQuoteReqId.equals(RfqIds.venueRfqId(own.rfqId()))) {
                rejectCallback.rejectBusiness(BUSINESS_REJECT_UNKNOWN_ID, quoteRespId,
                        "Unknown QuoteReqID: " + sentQuoteReqId);
                return false;
            }
            return true;
        }
        if (translator.rfqRole(sessionId).mayRequest()
                && translator.requesterRfqOf(sessionId, a.quoteId()) != null) {
            rejectCallback.rejectBusiness(BUSINESS_REJECT_OTHER, quoteRespId,
                    "QuoteID names both a quote shown to this session and one of its own: send QuoteReqID (131)");
            return false;
        }
        return true;
    }

    /// A dealer's answer: QuoteRespType 1 or 6, its values held exactly, and, for an accept, the dealer
    /// not killed or suspended (Rule RK-2).
    ///
    /// @return `true` when the answer was refused
    private boolean dealerAnswerRefused(final QuoteResponseAcceptor a, final int sessionId, final int firmId,
            final String quoteReqId, final String dealerQuoteId,
            final ArtioFixTranslator.RejectionCallback rejectCallback) {
        String quoteRespId = a.quoteRespId();
        if (!a.quoteRespTypeSet) {
            rejectCallback.rejectBusiness(BUSINESS_REJECT_OTHER, quoteRespId, "QuoteRespType (694) is required");
            return true;
        }
        int quoteRespType = a.quoteRespType;
        if (quoteRespType != QUOTE_RESP_HIT_LIFT && quoteRespType != QUOTE_RESP_PASS) {
            rejectCallback.rejectBusiness(BUSINESS_REJECT_OTHER, quoteRespId,
                    "QuoteRespType " + quoteRespType + " is not supported from a dealer (1 or 6)");
            return true;
        }
        String inexact = a.inexact != null ? a.inexact : a.priceProblem;
        if (inexact != null) {
            rejectCallback.rejectQuote(quoteReqId, dealerQuoteId, QUOTE_STATUS_REJECTED, inexact);
            return true;
        }
        String blocked = quoteRespType == QUOTE_RESP_HIT_LIFT
                ? translator.preTradeValidator().validateRfqParty(sessionId, firmId, 0) : null;
        if (blocked != null) {
            rejectCallback.rejectQuote(quoteReqId, dealerQuoteId, QUOTE_STATUS_REJECTED, blocked);
            return true;
        }
        return false;
    }

    /// T-0357 (Rule NEG-0, design "Counters"): refuses a counter, by BusinessMessageReject, while
    /// negotiation is off, or when its price or side is wrong ([#counterProblem]) or its Price is off
    /// the tick.
    ///
    /// @return `true` when refused
    private boolean refuseCounter(final QuoteResponseAcceptor a, final RfqIds.Rfq rfq,
                                  final ArtioFixTranslator.RejectionCallback rejectCallback) {
        String quoteRespId = a.quoteRespId();
        if (!translator.allowNegotiation()) {
            rejectCallback.rejectBusiness(BUSINESS_REJECT_OTHER, quoteRespId,
                    "Negotiation is not enabled for this venue");
            return true;
        }
        String priceProblem = a.priceProblem;
        if (priceProblem != null) {
            translator.rejectWithCause(rejectCallback, 0, RejectCause.VALIDATION_FAILED, priceProblem);
            return true;
        }
        if (refuseSide(a, rfq.side(), quoteRespId, rejectCallback)) {
            return true;
        }
        int tradeSide = tradeSide(a, rfq.side());
        String problem = counterProblem(a, tradeSide);
        if (problem != null) {
            rejectCallback.rejectBusiness(problem.startsWith("Price (44) is required")
                    ? BUSINESS_REJECT_FIELD_MISSING : BUSINESS_REJECT_OTHER, quoteRespId, problem);
            return true;
        }
        if (a.priceSet) {
            // T-0312: the field named is the side the counter trades.
            String tick = translator.preTradeValidator().validateRfqPrice(rfq.instrumentId(), tradeSide != 0,
                    a.price);
            if (tick != null) {
                translator.rejectWithCause(rejectCallback, 0, ValidationCauses.infer(tick), tick);
                return true;
            }
        }
        return false;
    }

    /// T-0312 (RQ-12, Feature 011 design "Two-way requests and size disclosure"): refuses, by
    /// BusinessMessageReject, a hit's or counter's Side (54) that is missing on a two-way request (380=5) or
    /// not 1 or 2 there, or not the request's side on a one-way request (380=0).
    ///
    /// @return `true` when refused
    private static boolean refuseSide(final QuoteResponseAcceptor a, final int requestSide,
                                      final String quoteRespId,
                                      final ArtioFixTranslator.RejectionCallback rejectCallback) {
        String problem = sideProblem(a, requestSide);
        if (problem == null) {
            return false;
        }
        rejectCallback.rejectBusiness(problem.equals(SIDE_REQUIRED) ? BUSINESS_REJECT_FIELD_MISSING
                : BUSINESS_REJECT_OTHER, quoteRespId, problem);
        return true;
    }

    /// T-0312: what is wrong with a hit's or counter's Side (54) on a request of `requestSide` (0 buy, 1 sell,
    /// 2 two-way), or `null`.
    static @Nullable String sideProblem(final QuoteResponseAcceptor a, final int requestSide) {
        if (requestSide == 2) {
            if (!a.sideSet) {
                return SIDE_REQUIRED;
            }
            return a.side == 1 || a.side == 2 ? null : "Side (54) must be 1 (Buy) or 2 (Sell) on a two-way request";
        }
        if (a.sideSet && a.side != (requestSide == 0 ? 1 : 2)) {
            return requestSide == 0 ? "Side (54) must be 1 (Buy) on this request"
                    : "Side (54) must be 2 (Sell) on this request";
        }
        return null;
    }

    /// T-0312: the side the requester trades, 0 buy or 1 sell: a one-way request's own, a two-way request's
    /// the one named (checked by [#sideProblem]).
    static int tradeSide(final QuoteResponseAcceptor a, final int requestSide) {
        if (requestSide != 2) {
            return requestSide;
        }
        return a.side == 1 ? 0 : 1;
    }

    /// T-0357: what is wrong with a counter's price, or `null`. Its price is Price (44) or the side's own
    /// field (OfferPx on a buy, BidPx on a sell), the two agreeing when both are sent; T-0312: the side is
    /// the one the counter trades ([#tradeSide]), whose Side [#sideProblem] has checked.
    static @Nullable String counterProblem(final QuoteResponseAcceptor a, final int tradeSide) {
        boolean buy = tradeSide == 0;
        boolean ownSet = buy ? a.offerPxSet : a.bidPxSet;
        long own = buy ? a.offerPx : a.bidPx;
        String ownName = buy ? "OfferPx (133)" : "BidPx (132)";
        if (!a.priceSet && !ownSet) {
            return "Price (44) is required on a counter, or " + ownName;
        }
        if (a.priceSet && ownSet && a.price != own) {
            return "Price (44) and " + ownName + " disagree";
        }
        if ((a.priceSet ? a.price : own) <= 0) {
            return "A counter's price must be above 0";
        }
        return null;
    }

    /// T-0357: the counter's price, on the side it trades (T-0312: 0 buy, 1 sell).
    private static long counterPrice(final QuoteResponseAcceptor a, final int tradeSide) {
        return a.priceSet ? a.price : tradeSide == 0 ? a.offerPx : a.bidPx;
    }

    /// T-0357: what the command carries as the counter's bid: its price on a sell.
    static long counterBid(final QuoteResponseAcceptor a, final int tradeSide) {
        return tradeSide == 0 ? 0L : counterPrice(a, tradeSide);
    }

    /// T-0357: what the command carries as the counter's offer: its price on a buy. T-0312: a two-way
    /// counter names its side, so the other side's price, if sent, is not passed on.
    static long counterOffer(final QuoteResponseAcceptor a, final int tradeSide) {
        return tradeSide == 0 ? counterPrice(a, tradeSide) : 0L;
    }
}
