/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.session.ArtioFixDecoders.QuoteAcceptor;
import com.soliscode.market.session.ArtioFixDecoders.QuoteCancelAcceptor;
import com.soliscode.market.session.ArtioFixTranslator.RejectionCallback;

import uk.co.real_logic.artio.dictionary.LongDictionary;
import uk.co.real_logic.artio.otf.OtfParser;

/// A dealer's `Quote (35=S)` and `QuoteCancel (35=Z)`, translated for the order-entry acceptor. Part
/// of [ArtioFixTranslator], whose RFQ id store, roles and pre-trade checks it uses; single-threaded
/// like it.
final class ArtioQuoteTranslator {

    private static final Logger LOG = LoggerFactory.getLogger(ArtioQuoteTranslator.class);
    private static final int BUSINESS_REJECT_NOT_AUTHORIZED = 6;
    private static final int QUOTE_STATUS_REJECTED = 5;
    private static final int QUOTE_STATUS_NOT_FOUND = 9;
    private static final int QUOTE_CANCEL_ALL = 4;

    private final ArtioFixTranslator translator;
    private final QuoteAcceptor quoteAcceptor = new QuoteAcceptor();
    private final QuoteCancelAcceptor quoteCancelAcceptor = new QuoteCancelAcceptor();
    private final OtfParser quoteParser = new OtfParser(quoteAcceptor, new LongDictionary());
    private final OtfParser quoteCancelParser = new OtfParser(quoteCancelAcceptor, new LongDictionary());

    /// Creates the translator part for `translatorArg`.
    ///
    /// @param translatorArg the order-entry translator
    ArtioQuoteTranslator(final ArtioFixTranslator translatorArg) {
        this.translator = translatorArg;
    }

    /// Translates a `Quote` (35=S).
    ///
    /// T-0301: the dealer names the RFQ by the venue's QuoteReqID (`R` and digits) and its quote by
    /// its own QuoteID, which must be new to its session (one id space with its ClOrdIDs and
    /// QuoteRespIDs). The engine is told the dealer's id, so that it can check the dealer was
    /// invited.
    ///
    /// @param buffer body buffer
    /// @param offset start offset
    /// @param length body length
    /// @param sessionId session identifier
    /// @param dealerId the id the RFQ engine knows the dealer by (its dealer id, or `sessionId`)
    /// @param firmId the session's firm, 0 for none (T-0308: a firm suspended or killed may not quote)
    /// @param rateLimitCtx the session's rate-limit state, or `null`
    /// @param rejectCallback rejection callback
    /// @return a populated command, or `null` if rejected
    @Nullable RfqCommand translateQuote(final DirectBuffer buffer, final int offset, final int length,
            final int sessionId, final int dealerId, final int firmId,
            final @Nullable SessionRateLimitContext rateLimitCtx, final RejectionCallback rejectCallback) {
        try {
            quoteAcceptor.reset();
            quoteParser.onMessage(buffer, offset, length);
            QuoteAcceptor a = quoteAcceptor;
            String quoteReqId = a.quoteReqId();
            String dealerQuoteId = a.quoteIdSet ? a.quoteId() : "";

            RfqIds.Rfq rfq = quotedRfq(a, sessionId, quoteReqId, dealerQuoteId, rejectCallback);
            if (rfq == null || quoteRefused(a, rfq, sessionId, firmId, quoteReqId, dealerQuoteId, rejectCallback)) {
                return null;
            }
            // T-0303 (Feature 011 Rule Q-S-6): the quote's own expiry; the engine checks it against
            // the clock and the RFQ's ExpireTime.
            long validUntil = 0L;
            String validUntilTime = a.validUntilTime();
            if (!validUntilTime.isEmpty()) {
                validUntil = GtdExpiryTime.utcMillis(validUntilTime);
                if (validUntil < 0) {
                    rejectCallback.rejectQuote(quoteReqId, dealerQuoteId, QUOTE_STATUS_REJECTED,
                            "ValidUntilTime (62) is not a UTCTimestamp: " + validUntilTime);
                    return null;
                }
            }
            if (translator.preTradeValidator().rateLimitStep("S", rateLimitCtx) != null) {
                return null; // throttled (Feature 027): its reply is the session layer's
            }
            long quoteId = translator.rfqIds().newQuote(translator.participant(sessionId), sessionId, dealerQuoteId,
                    rfq.rfqId());
            if (quoteId < 0) {
                rejectCallback.rejectQuote(quoteReqId, dealerQuoteId, QUOTE_STATUS_REJECTED,
                        "QuoteID " + dealerQuoteId + " has already been used");
                return null;
            }
            return quoteCommand(a, sessionId, dealerId, rfq.rfqId(), quoteId, validUntil);
        } catch (final Exception e) {
            LOG.error("Failed to translate Quote", e);
            rejectCallback.rejectOrder(0, "Internal error");
            return null;
        }
    }

    /// The RFQ a Quote names by the venue's QuoteReqID (or a list's id and the Instrument naming its
    /// line, T-0355), when the session may quote and the quote has a QuoteID.
    ///
    /// @return the RFQ, or `null` when the quote was refused
    private RfqIds.@Nullable Rfq quotedRfq(final QuoteAcceptor a, final int sessionId, final String quoteReqId,
            final String dealerQuoteId, final RejectionCallback rejectCallback) {
        if (!translator.rfqRole(sessionId).mayQuote()) {
            rejectCallback.rejectBusiness(BUSINESS_REJECT_NOT_AUTHORIZED, dealerQuoteId,
                    "Session may not quote (its RFQ role is REQUESTER)");
            return null;
        }
        RfqIds.Rfq rfq = translator.rfqIds().dealerRfq(quoteReqId);
        // T-0355: QuoteReqID a list's id, the Instrument naming the line.
        RfqIds.RfqList list = rfq == null ? translator.rfqIds().dealerList(quoteReqId) : null;
        if (list != null) {
            rfq = translator.rfqLists().lineOf(list, a.instrument);
            if (rfq == null) {
                rejectCallback.rejectQuote(quoteReqId, dealerQuoteId.isEmpty() ? null : dealerQuoteId,
                        QUOTE_STATUS_REJECTED, ArtioRfqListTranslator.notOnList(list, a.instrument));
                return null;
            }
        }
        if (rfq == null) {
            rejectCallback.rejectQuote(quoteReqId, dealerQuoteId, QUOTE_STATUS_REJECTED,
                    "Unknown QuoteReqID: " + quoteReqId);
            return null;
        }
        if (dealerQuoteId.isEmpty()) {
            // T-0351: the report names no quote of the dealer's, so its QuoteID is the RFQ's id.
            rejectCallback.rejectQuote(quoteReqId, RfqIds.venueRfqId(rfq.rfqId()), QUOTE_STATUS_REJECTED,
                    "QuoteID is required");
            return null;
        }
        return rfq;
    }

    /// T-0288: a quote's prices and sizes held exactly and within the instrument's limits; T-0308:
    /// its party allowed to quote; T-0301: its QuoteID not a ClOrdID of the session's.
    ///
    /// @return `true` when the quote was refused
    private boolean quoteRefused(final QuoteAcceptor a, final RfqIds.Rfq rfq, final int sessionId, final int firmId,
            final String quoteReqId, final String dealerQuoteId, final RejectionCallback rejectCallback) {
        // T-0288: a price or size the venue cannot hold exactly, or a price the order book would
        // refuse, is refused with a rejecting QuoteStatusReport.
        String refusal = a.inexact != null ? a.inexact
                : translator.rfqPriceRefusal(rfq.instrumentId(), a.bidPx, a.offerPx);
        refusal = refusal != null ? refusal : translator.preTradeValidator().validateRfqParty(sessionId, firmId,
                translator.accountIdOf(a.account()));
        if (refusal != null) {
            rejectCallback.rejectQuote(quoteReqId, dealerQuoteId, QUOTE_STATUS_REJECTED, refusal);
            return true;
        }
        if (translator.isClOrdIdUsed(dealerQuoteId)) {
            rejectCallback.rejectQuote(quoteReqId, dealerQuoteId, QUOTE_STATUS_REJECTED,
                    "QuoteID " + dealerQuoteId + " is already used as a ClOrdID");
            return true;
        }
        return false;
    }

    /// The command for a Quote that passed every check.
    private RfqCommand quoteCommand(final QuoteAcceptor a, final int sessionId, final int dealerId, final long rfqId,
            final long quoteId, final long validUntil) {
        // T-0358: a size sent at 0 is passed on as -1, apart from one not sent (0), and the engine refuses
        // a size below 0 on a side the requester may take.
        MutableRfqCommand cmd = new MutableRfqCommand();
        cmd.commandType(2)
                .sessionId(dealerId).participantId(participantId(sessionId))
                .rfqId(rfqId)
                .quoteId(quoteId)
                .bidPrice(a.bidPxSet ? a.bidPx : 0L)
                .askPrice(a.offerPxSet ? a.offerPx : 0L)
                .bidQuantity(sentSize(a.bidSizeSet, a.bidSize))
                .askQuantity(sentSize(a.offerSizeSet, a.offerSize))
                // T-0358: OrderQty alone (0 when absent), so the engine reads each side's size on its own.
                .quantity(sentSize(a.orderQtySet, a.orderQty))
                .quoteType(a.quoteTypeSet ? a.quoteType : 0xFF)
                .expireTimeMs(validUntil)
                .accountId(translator.accountIdOf(a.account()));
        return cmd;
    }

    /// The RFQ engine's id for the session's participant.
    private int participantId(final int sessionId) {
        return translator.rfqIds().participantId(translator.participant(sessionId));
    }

    /// T-0358: a Quote's size as the engine reads it: 0 when not sent, -1 when sent at 0, else as sent.
    private static long sentSize(final boolean set, final long value) {
        if (!set) {
            return 0L;
        }
        return value == 0L ? -1L : value;
    }

    /// Translates a `QuoteCancel` (35=Z): a dealer withdraws its quote (QuoteCancelType 1, the quote
    /// named by its QuoteID) or all its quotes (4; on the RFQ named, or on every RFQ).
    ///
    /// T-0301 (ADR 047): the QuoteCancel belongs to the quote's originator. A requester's
    /// QuoteCancel naming its own RFQ is refused: it ends the RFQ with QuoteResponse Pass.
    ///
    /// @param buffer body buffer
    /// @param offset start offset
    /// @param length body length
    /// @param sessionId session identifier
    /// @param dealerId the id the RFQ engine knows the dealer by (its dealer id, or `sessionId`)
    /// @param rateLimitCtx the session's rate-limit state, or `null`
    /// @param rejectCallback rejection callback
    /// @return a populated command, or `null` if rejected
    @Nullable RfqCommand translateQuoteCancel(
            final DirectBuffer buffer, final int offset, final int length,
            final int sessionId, final int dealerId, final @Nullable SessionRateLimitContext rateLimitCtx,
            final RejectionCallback rejectCallback) {
        try {
            quoteCancelAcceptor.reset();
            quoteCancelParser.onMessage(buffer, offset, length);
            QuoteCancelAcceptor a = quoteCancelAcceptor;
            String quoteReqId = a.quoteReqIdSet ? a.quoteReqId() : "";
            String dealerQuoteId = a.quoteId();

            if (!quoteCancelAllowed(sessionId, quoteReqId, rejectCallback)) {
                return null;
            }

            long rfqId;
            long quoteId;
            if (a.quoteCancelType == QUOTE_CANCEL_ALL) {
                rfqId = cancelAllRfqId(quoteReqId, dealerQuoteId, rejectCallback);
                if (rfqId < 0) {
                    return null;
                }
                quoteId = 0L;
            } else {
                RfqIds.Quote quote = translator.rfqIds().dealerQuote(translator.participant(sessionId), dealerQuoteId);
                if (quote == null) {
                    rejectCallback.rejectQuote(quoteReqId, dealerQuoteId, QUOTE_STATUS_NOT_FOUND,
                            "No live quote " + dealerQuoteId + " of this dealer");
                    return null;
                }
                rfqId = quote.rfqId();
                quoteId = quote.quoteId();
            }

            if (translator.preTradeValidator().rateLimitStep("Z", rateLimitCtx) != null) {
                return null; // throttled (Feature 027): its reply is the session layer's
            }
            MutableRfqCommand cmd = new MutableRfqCommand();
            cmd.commandType(3)
                    .sessionId(dealerId).participantId(participantId(sessionId))
                    .rfqId(rfqId)
                    .quoteId(quoteId);
            return cmd;
        } catch (final Exception e) {
            LOG.error("Failed to translate QuoteCancel", e);
            rejectCallback.rejectCancel("Internal error");
            return null;
        }
    }

    /// T-0301 (ADR 047): a QuoteCancel is the quote originator's. A requester naming its own RFQ is
    /// refused (it ends the RFQ with QuoteResponse Pass), as is a session that may not quote.
    ///
    /// @return `false` when the QuoteCancel was refused
    private boolean quoteCancelAllowed(final int sessionId, final String quoteReqId,
            final RejectionCallback rejectCallback) {
        if (!quoteReqId.isEmpty() && (translator.rfqIds().requesterRfq(sessionId, quoteReqId) != null
                || translator.rfqIds().requesterList(sessionId, quoteReqId) != null)) {
            rejectCallback.rejectBusiness(BUSINESS_REJECT_NOT_AUTHORIZED, quoteReqId,
                    "A requester ends its RFQ with QuoteResponse QuoteRespType 6 (Pass)");
            return false;
        }
        if (!translator.rfqRole(sessionId).mayQuote()) {
            rejectCallback.rejectBusiness(BUSINESS_REJECT_NOT_AUTHORIZED, quoteReqId,
                    "Session may not withdraw quotes (its RFQ role is REQUESTER)");
            return false;
        }
        return true;
    }

    /// The RFQ a QuoteCancel of all the dealer's quotes (QuoteCancelType 4) names: an RFQ, a list
    /// (T-0355: every line of it), or none for every RFQ.
    ///
    /// @return the RFQ's or list's id, 0 for every RFQ, or -1 when the QuoteCancel was refused
    private long cancelAllRfqId(final String quoteReqId, final String dealerQuoteId,
            final RejectionCallback rejectCallback) {
        if (quoteReqId.isEmpty()) {
            return 0L;
        }
        RfqIds.Rfq rfq = translator.rfqIds().dealerRfq(quoteReqId);
        if (rfq != null) {
            return rfq.rfqId();
        }
        RfqIds.RfqList list = translator.rfqIds().dealerList(quoteReqId);
        if (list != null) {
            return list.listId();
        }
        rejectCallback.rejectQuote(quoteReqId, dealerQuoteId, QUOTE_STATUS_NOT_FOUND,
                "Unknown QuoteReqID: " + quoteReqId);
        return -1L;
    }
}
