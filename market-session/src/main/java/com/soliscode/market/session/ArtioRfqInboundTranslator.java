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
import com.soliscode.market.session.ArtioFixDecoders.QuoteRequestRejectAcceptor;
import com.soliscode.market.session.ArtioFixDecoders.QuoteStatusRequestAcceptor;

import uk.co.real_logic.artio.dictionary.LongDictionary;
import uk.co.real_logic.artio.otf.OtfParser;

/// T-0303 (Feature 011 RQ-3): the inbound RFQ messages added for the lifecycle, translated for the
/// order-entry acceptor: a dealer's pass (QuoteRequestReject 35=AG, reason 10) and
/// QuoteStatusRequest (35=a). Part of [ArtioFixTranslator], whose RFQ id store, roles and
/// instrument lookup it uses; single-threaded like it.
final class ArtioRfqInboundTranslator {

    /// T-0363: the refusals of a SubscriptionRequestType (263) other than 0 or 1.
    static final String NO_SUBSCRIPTION =
            "SubscriptionRequestType (263) 2: there is no subscription to end; the venue sends each change";
    static final String BAD_SUBSCRIPTION = "SubscriptionRequestType (263) must be 0, 1 or 2";

    private static final Logger LOG = LoggerFactory.getLogger(ArtioRfqInboundTranslator.class);
    private static final int BUSINESS_REJECT_OTHER = 0;
    private static final int BUSINESS_REJECT_UNKNOWN_ID = 1;
    private static final int BUSINESS_REJECT_NOT_AUTHORIZED = 6;
    /// QuoteRequestRejectReason 10, Pass: a dealer declines to quote.
    private static final int QRR_PASS = 10;

    private final ArtioFixTranslator translator;
    private final QuoteRequestRejectAcceptor quoteRequestRejectAcceptor = new QuoteRequestRejectAcceptor();
    private final QuoteStatusRequestAcceptor quoteStatusRequestAcceptor = new QuoteStatusRequestAcceptor();
    /// T-0355: read with the QuoteRequestReject's groups, for a pass of several lines of a list.
    private final RelatedSymbolsParser quoteRequestRejectParser =
            new RelatedSymbolsParser(quoteRequestRejectAcceptor, "QuoteRequestReject");
    private final OtfParser quoteStatusRequestParser =
            new OtfParser(quoteStatusRequestAcceptor, new LongDictionary());
    // What the last QuoteStatusRequest's QuoteID named ([#resolveNamed]); single-threaded.
    private long namedQuoteId;
    private long namedRfqId;
    private RfqIds.@Nullable RfqList namedList;

    /// Creates the translator part for `translatorArg`.
    ///
    /// @param translatorArg the order-entry translator
    ArtioRfqInboundTranslator(final ArtioFixTranslator translatorArg) {
        this.translator = translatorArg;
    }

    /// T-0303 (Feature 011 Rule Q-S-4, api-contracts "RFQ over FIX 4.4", 3): translates a dealer's
    /// `QuoteRequestReject (35=AG)` with QuoteRequestRejectReason 10 (Pass): it declines to quote on
    /// the RFQ named by the venue's QuoteReqID.
    ///
    /// @param buffer body buffer
    /// @param offset start offset
    /// @param length body length
    /// @param sessionId session identifier
    /// @param rejectCallback rejection callback
    /// @return a populated command, or `null` if refused
    @Nullable RfqCommand translateQuoteRequestReject(
            final DirectBuffer buffer, final int offset, final int length,
            final int sessionId, final ArtioFixTranslator.RejectionCallback rejectCallback) {
        try {
            quoteRequestRejectAcceptor.reset();
            quoteRequestRejectParser.onMessage(translator.fixt(), buffer, offset, length);
            QuoteRequestRejectAcceptor a = quoteRequestRejectAcceptor;
            String quoteReqId = a.quoteReqId();
            if (!translator.rfqRole(sessionId).mayQuote()) {
                rejectCallback.rejectBusiness(BUSINESS_REJECT_NOT_AUTHORIZED, quoteReqId,
                        "Session may not decline quote requests (its RFQ role is REQUESTER)");
                return null;
            }
            if (!a.reasonSet || a.reason != QRR_PASS) {
                rejectCallback.rejectBusiness(BUSINESS_REJECT_OTHER, quoteReqId,
                        "A dealer declines with QuoteRequestRejectReason (658) 10 (Pass)");
                return null;
            }
            RfqIds.Rfq rfq = translator.rfqIds().dealerRfq(quoteReqId);
            RfqIds.RfqList list = rfq == null ? translator.rfqIds().dealerList(quoteReqId) : null;
            if (list != null) {
                return passOfList(list, a, sessionId, quoteReqId, rejectCallback);
            }
            if (rfq == null) {
                rejectCallback.rejectBusiness(BUSINESS_REJECT_UNKNOWN_ID, quoteReqId,
                        "Unknown QuoteReqID: " + quoteReqId);
                return null;
            }
            MutableRfqCommand cmd = new MutableRfqCommand();
            cmd.commandType(6)
                    .sessionId(sessionId)
                    .rfqId(rfq.rfqId())
                    .instrumentId(rfq.instrumentId());
            return cmd;
        } catch (final Exception e) {
            LOG.error("Failed to translate QuoteRequestReject", e);
            rejectCallback.rejectBusiness(BUSINESS_REJECT_OTHER, quoteRequestRejectAcceptor.quoteReqId(),
                    "Internal error");
            return null;
        }
    }

    /// T-0303 (api-contracts "RFQ over FIX 4.4", 9): translates a `QuoteStatusRequest (35=a)`. The
    /// instrument narrows it (none: every instrument), and so does a QuoteID: the dealer's own for
    /// its quotes, the venue's for the quotes a requester was shown. The engine answers with one
    /// QuoteStatusReport per live quote, or QuoteStatus 9.
    /// T-0363: Symbol `[N/A]` is every instrument, a QuoteID that is an RFQ's id (`R` and digits)
    /// narrows it to that RFQ, and the participant is named so that what its disconnects ended is
    /// reported too. SubscriptionRequestType (263) 0 or 1 is answered as a snapshot (the venue sends
    /// each change anyway); 2 and any other value are refused (QuoteStatus 5).
    ///
    /// @param buffer body buffer
    /// @param offset start offset
    /// @param length body length
    /// @param sessionId session identifier
    /// @param rejectCallback rejection callback
    /// @return a populated command, or `null` if answered here
    @Nullable RfqCommand translateQuoteStatusRequest(
            final DirectBuffer buffer, final int offset, final int length,
            final int sessionId, final ArtioFixTranslator.RejectionCallback rejectCallback) {
        try {
            quoteStatusRequestAcceptor.reset();
            quoteStatusRequestParser.onMessage(buffer, offset, length);
            QuoteStatusRequestAcceptor a = quoteStatusRequestAcceptor;
            String statusReqId = a.statusReqId();
            String named = a.quoteId();
            if (subscriptionRefused(a, rejectCallback)) {
                return null;
            }
            int instrumentId = statusInstrument(a, rejectCallback);
            if (instrumentId < 0) {
                return null;
            }
            String participant = translator.participant(sessionId);
            String idProblem = RfqIds.clientIdRefusal(statusReqId, "QuoteStatusReqID (649)");
            if (idProblem != null) {
                rejectCallback.rejectQuoteStatusRequest(statusReqId, nonEmpty(named), RfqStatusRefusals.REJECTED,
                        idProblem);
                return null;
            }
            if (!resolveNamed(named, participant, statusReqId, rejectCallback)) {
                return null;
            }
            // ADR 065: the engine gives the reference its answers echo, its context records naming the
            // QuoteStatusReqID and the QuoteID named as sent, which an answer that finds nothing echoes; the
            // engine finds a dealer's own QuoteID when no venue id is named.
            MutableRfqCommand cmd = new MutableRfqCommand();
            cmd.commandType(10)
                    .sessionId(sessionId)
                    .clientId(statusReqId)
                    .quoteClientId(named)
                    .instrumentId(instrumentId)
                    .rfqId(namedRfqId)
                    .quoteId(namedQuoteId);
            RfqIds.RfqList list = namedList;
            if (namedRfqId != 0L && list != null) {
                // The engine matches the lines by their ids: what a disconnect ended is kept by line.
                for (int i = 0; i < list.lineCount(); i++) {
                    cmd.addLine(list.lineRfqId(i));
                }
            }
            return cmd;
        } catch (final Exception e) {
            LOG.error("Failed to translate QuoteStatusRequest", e);
            rejectCallback.rejectQuoteStatusRequest(quoteStatusRequestAcceptor.statusReqId(), null, "Internal error");
            return null;
        }
    }

    /// T-0363: SubscriptionRequestType (263) absent, 0 or 1 is answered as a snapshot; 2 and any other
    /// value are refused (QuoteStatus 5).
    ///
    /// @return `true` when the request was refused
    private static boolean subscriptionRefused(final QuoteStatusRequestAcceptor a,
            final ArtioFixTranslator.RejectionCallback rejectCallback) {
        String subscription = a.subscriptionRequestType();
        if (subscription.isEmpty() || "0".equals(subscription) || "1".equals(subscription)) {
            return false;
        }
        rejectCallback.rejectQuoteStatusRequest(a.statusReqId(), nonEmpty(a.quoteId()), RfqStatusRefusals.REJECTED,
                "2".equals(subscription) ? NO_SUBSCRIPTION : BAD_SUBSCRIPTION);
        return true;
    }

    /// The instrument a QuoteStatusRequest narrows the answer to; 0 for every instrument (none named, or
    /// Symbol `[N/A]`).
    ///
    /// @return the instrument id, 0, or -1 when the request was refused
    private int statusInstrument(final QuoteStatusRequestAcceptor a,
            final ArtioFixTranslator.RejectionCallback rejectCallback) {
        String symbol = a.symbol();
        String securityId = a.securityId();
        boolean bySymbol = !symbol.isEmpty() && !RfqIds.NO_SYMBOL.equals(symbol);
        if (!bySymbol && securityId.isEmpty()) {
            return 0;
        }
        int instrumentId = translator.resolveInstrument(bySymbol, symbol, securityId, a.securityIdSource());
        if (instrumentId < 0) {
            rejectCallback.rejectQuoteStatusRequest(a.statusReqId(), nonEmpty(a.quoteId()),
                    translator.lastInstrumentRefusal());
        }
        return instrumentId;
    }

    /// What a QuoteStatusRequest's QuoteID names, into [#namedQuoteId], [#namedRfqId] and [#namedList]: a
    /// quote the requester was shown, an RFQ's id, (T-0355) a list's id, or, with none of them, the dealer's
    /// own quote, which the engine finds.
    ///
    /// @return `false` when the request was refused
    private boolean resolveNamed(final String named, final String participant, final String statusReqId,
            final ArtioFixTranslator.RejectionCallback rejectCallback) {
        namedQuoteId = 0L;
        namedRfqId = 0L;
        namedList = null;
        if (named.isEmpty()) {
            return true;
        }
        // ADR 065: the command carries the id as sent (the engine journals it for the echo), so it must fit.
        String idProblem = RfqIds.clientIdRefusal(named, "QuoteID (117)");
        if (idProblem != null) {
            rejectCallback.rejectQuoteStatusRequest(statusReqId, named, "Unknown QuoteID: " + named);
            return false;
        }
        RfqIds ids = translator.rfqIds();
        long venueQuote = RfqIds.parse(RfqIds.QUOTE_PREFIX, named);
        if (ids.dealerQuote(participant, named) == null && venueQuote > 0) {
            namedQuoteId = venueQuote;
            return true;
        }
        long rfqId = RfqIds.parse(RfqIds.RFQ_PREFIX, named);
        if (ids.dealerQuote(participant, named) == null && rfqId > 0) {
            namedRfqId = rfqId;
            return true;
        }
        // T-0355: a list's id narrows the answer to its lines (the engine matches them).
        RfqIds.RfqList list = ids.dealerQuote(participant, named) == null ? ids.dealerList(named) : null;
        if (list != null) {
            namedRfqId = list.listId();
            namedList = list;
            return true;
        }
        // ADR 065 (section 4): the dealer's own QuoteID, which the engine finds (even one sent just before).
        return true;
    }

    /// T-0355 (Feature 011 design "Lists"): a dealer's pass naming a list by its id, the lines passed
    /// on named by their instruments in NoRelatedSym: one DEALER_PASS command carrying every line
    /// named, or, if any instrument is on no line of the list, a refusal passing none.
    private @Nullable RfqCommand passOfList(final RfqIds.RfqList list, final QuoteRequestRejectAcceptor a,
                                            final int sessionId, final String quoteReqId,
                                            final ArtioFixTranslator.RejectionCallback rejectCallback) {
        MutableRfqCommand cmd = new MutableRfqCommand();
        cmd.commandType(6)
                .sessionId(sessionId)
                .rfqId(list.listId());
        for (int i = 0; i < a.entries; i++) {
            RfqIds.Rfq line = translator.rfqLists().lineOf(list, a.entry(i));
            if (line == null) {
                rejectCallback.rejectBusiness(BUSINESS_REJECT_OTHER, quoteReqId,
                        ArtioRfqListTranslator.notOnList(list, a.entry(i)));
                return null;
            }
            if (!passes(cmd, line.rfqId())) {
                cmd.addLine(line.rfqId());
            }
        }
        if (cmd.lineCount() == 0) {
            rejectCallback.rejectBusiness(BUSINESS_REJECT_OTHER, quoteReqId,
                    "NoRelatedSym (146) names no line of list " + RfqIds.venueListId(list.listId()));
            return null;
        }
        return cmd;
    }

    /// Whether the pass already carries the line (a line named twice is passed once).
    private static boolean passes(final MutableRfqCommand cmd, final long rfqId) {
        for (int i = 0; i < cmd.lineCount(); i++) {
            if (cmd.lineRfqId(i) == rfqId) {
                return true;
            }
        }
        return false;
    }

    private static @Nullable String nonEmpty(final String value) {
        return value.isEmpty() ? null : value;
    }
}
