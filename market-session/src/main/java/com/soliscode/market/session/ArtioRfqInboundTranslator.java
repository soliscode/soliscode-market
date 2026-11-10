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
    private final OtfParser quoteRequestRejectParser =
            new OtfParser(quoteRequestRejectAcceptor, FixGroupFields.of("QuoteRequestReject"));
    private final OtfParser quoteStatusRequestParser =
            new OtfParser(quoteStatusRequestAcceptor, new LongDictionary());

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
    /// @param dealerId the id the RFQ engine knows the dealer by
    /// @param rejectCallback rejection callback
    /// @return a populated command, or `null` if refused
    @Nullable RfqCommand translateQuoteRequestReject(
            final DirectBuffer buffer, final int offset, final int length,
            final int sessionId, final int dealerId, final ArtioFixTranslator.RejectionCallback rejectCallback) {
        try {
            quoteRequestRejectAcceptor.reset();
            quoteRequestRejectParser.onMessage(buffer, offset, length);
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
                return passOfList(list, a, sessionId, dealerId, quoteReqId, rejectCallback);
            }
            if (rfq == null) {
                rejectCallback.rejectBusiness(BUSINESS_REJECT_UNKNOWN_ID, quoteReqId,
                        "Unknown QuoteReqID: " + quoteReqId);
                return null;
            }
            MutableRfqCommand cmd = new MutableRfqCommand();
            cmd.commandType(6)
                    .sessionId(dealerId)
                    .participantId(translator.rfqIds().participantId(translator.participant(sessionId))) // ADR 048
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
    /// @param dealerId the id the RFQ engine knows the session by as a dealer
    /// @param rejectCallback rejection callback
    /// @return a populated command, or `null` if answered here
    @Nullable RfqCommand translateQuoteStatusRequest(
            final DirectBuffer buffer, final int offset, final int length,
            final int sessionId, final int dealerId, final ArtioFixTranslator.RejectionCallback rejectCallback) {
        try {
            quoteStatusRequestAcceptor.reset();
            quoteStatusRequestParser.onMessage(buffer, offset, length);
            QuoteStatusRequestAcceptor a = quoteStatusRequestAcceptor;
            String statusReqId = a.statusReqId();
            String named = a.quoteId();
            String subscription = a.subscriptionRequestType();
            if (!subscription.isEmpty() && !"0".equals(subscription) && !"1".equals(subscription)) {
                rejectCallback.rejectQuoteStatusRequest(statusReqId, nonEmpty(named), RfqStatusRefusals.REJECTED,
                        "2".equals(subscription) ? NO_SUBSCRIPTION : BAD_SUBSCRIPTION);
                return null;
            }
            int instrumentId = 0;
            String symbol = a.symbol();
            String securityId = a.securityId();
            boolean bySymbol = !symbol.isEmpty() && !RfqIds.NO_SYMBOL.equals(symbol);
            if (bySymbol || !securityId.isEmpty()) {
                instrumentId = translator.resolveInstrument(bySymbol, symbol, securityId, a.securityIdSource());
                if (instrumentId < 0) {
                    rejectCallback.rejectQuoteStatusRequest(statusReqId, nonEmpty(named),
                            translator.lastInstrumentRefusal());
                    return null;
                }
            }
            RfqIds ids = translator.rfqIds();
            String participant = translator.participant(sessionId);
            long quoteId = 0L;
            long rfqId = 0L;
            RfqIds.@Nullable RfqList list = null;
            if (!named.isEmpty()) {
                RfqIds.Quote own = ids.dealerQuote(participant, named);
                RfqIds.Quote quote = own != null ? own : ids.venueQuote(named);
                RfqIds.Rfq rfq = quote == null ? ids.dealerRfq(named) : null;
                // T-0355: a list's id narrows the answer to its lines (the engine matches them).
                list = quote == null && rfq == null ? ids.dealerList(named) : null;
                if (quote != null) {
                    quoteId = quote.quoteId();
                } else if (rfq != null) {
                    rfqId = rfq.rfqId();
                } else if (list != null) {
                    rfqId = list.listId();
                } else {
                    rejectCallback.rejectQuoteStatusRequest(statusReqId, named, "Unknown QuoteID: " + named);
                    return null;
                }
            }
            MutableRfqCommand cmd = new MutableRfqCommand();
            cmd.commandType(10)
                    .sessionId(sessionId)
                    .dealerId(translator.rfqRole(sessionId).mayQuote() ? dealerId : 0)
                    .participantId(ids.participantId(participant))
                    .instrumentId(instrumentId)
                    .rfqId(rfqId)
                    .quoteId(quoteId)
                    .requestRef(ids.registerStatusRequest(statusReqId, named));
            if (rfqId != 0L && list != null) {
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

    /// T-0355 (Feature 011 design "Lists"): a dealer's pass naming a list by its id, the lines passed
    /// on named by their instruments in NoRelatedSym: one DEALER_PASS command carrying every line
    /// named, or, if any instrument is on no line of the list, a refusal passing none.
    private @Nullable RfqCommand passOfList(final RfqIds.RfqList list, final QuoteRequestRejectAcceptor a,
                                            final int sessionId, final int dealerId, final String quoteReqId,
                                            final ArtioFixTranslator.RejectionCallback rejectCallback) {
        MutableRfqCommand cmd = new MutableRfqCommand();
        cmd.commandType(6)
                .sessionId(dealerId)
                .participantId(translator.rfqIds().participantId(translator.participant(sessionId)))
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
