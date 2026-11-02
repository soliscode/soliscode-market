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

    private static final Logger log = LoggerFactory.getLogger(ArtioRfqInboundTranslator.class);
    private static final int BUSINESS_REJECT_OTHER = 0;
    private static final int BUSINESS_REJECT_UNKNOWN_ID = 1;
    private static final int BUSINESS_REJECT_NOT_AUTHORIZED = 6;
    /// QuoteRequestRejectReason 10, Pass: a dealer declines to quote.
    private static final int QRR_PASS = 10;

    private final ArtioFixTranslator translator;
    private final QuoteRequestRejectAcceptor quoteRequestRejectAcceptor = new QuoteRequestRejectAcceptor();
    private final QuoteStatusRequestAcceptor quoteStatusRequestAcceptor = new QuoteStatusRequestAcceptor();
    private final OtfParser quoteRequestRejectParser =
            new OtfParser(quoteRequestRejectAcceptor, new LongDictionary());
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
            if (rfq == null) {
                rejectCallback.rejectBusiness(BUSINESS_REJECT_UNKNOWN_ID, quoteReqId,
                        "Unknown QuoteReqID: " + quoteReqId);
                return null;
            }
            MutableRfqCommand cmd = new MutableRfqCommand();
            cmd.commandType(6)
                    .sessionId(dealerId)
                    .rfqId(rfq.rfqId())
                    .instrumentId(rfq.instrumentId());
            return cmd;
        } catch (Exception e) {
            log.error("Failed to translate QuoteRequestReject", e);
            rejectCallback.rejectBusiness(BUSINESS_REJECT_OTHER, quoteRequestRejectAcceptor.quoteReqId(),
                    "Internal error");
            return null;
        }
    }

    /// T-0303 (api-contracts "RFQ over FIX 4.4", 9): translates a `QuoteStatusRequest (35=a)`. The
    /// instrument narrows it (none: every instrument), and so does a QuoteID: the dealer's own for
    /// its quotes, the venue's for the quotes a requester was shown. The engine answers with one
    /// QuoteStatusReport per live quote, or QuoteStatus 9.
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
            int instrumentId = 0;
            String symbol = a.symbol();
            String securityId = a.securityId();
            if (!symbol.isEmpty() || !securityId.isEmpty()) {
                instrumentId = translator.resolveInstrument(!symbol.isEmpty(), symbol, securityId,
                        a.securityIdSource());
                if (instrumentId < 0) {
                    rejectCallback.rejectQuoteStatusRequest(statusReqId, nonEmpty(a.quoteId()),
                            translator.lastInstrumentRefusal());
                    return null;
                }
            }
            long quoteId = 0L;
            String named = a.quoteId();
            if (!named.isEmpty()) {
                RfqIds.Quote own = translator.rfqIds().dealerQuote(translator.participant(sessionId), named);
                RfqIds.Quote quote = own != null ? own : translator.rfqIds().venueQuote(named);
                if (quote == null) {
                    rejectCallback.rejectQuoteStatusRequest(statusReqId, named, "Unknown QuoteID: " + named);
                    return null;
                }
                quoteId = quote.quoteId();
            }
            MutableRfqCommand cmd = new MutableRfqCommand();
            cmd.commandType(10)
                    .sessionId(sessionId)
                    .dealerId(translator.rfqRole(sessionId).mayQuote() ? dealerId : 0)
                    .instrumentId(instrumentId)
                    .quoteId(quoteId)
                    .requestRef(translator.rfqIds().registerStatusRequest(statusReqId));
            return cmd;
        } catch (Exception e) {
            log.error("Failed to translate QuoteStatusRequest", e);
            rejectCallback.rejectQuoteStatusRequest(quoteStatusRequestAcceptor.statusReqId(), null, "Internal error");
            return null;
        }
    }

    private static @Nullable String nonEmpty(final String value) {
        return value.isEmpty() ? null : value;
    }
}
