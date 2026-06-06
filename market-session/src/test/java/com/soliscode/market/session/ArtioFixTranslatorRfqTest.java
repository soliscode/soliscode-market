package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Account;
import com.soliscode.market.api.Firm;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.refdata.InMemoryMembershipService;
import com.soliscode.market.session.artiogen.builder.QuoteCancelEncoder;
import com.soliscode.market.session.artiogen.builder.QuoteEncoder;
import com.soliscode.market.session.artiogen.builder.QuoteRequestEncoder;
import com.soliscode.market.session.artiogen.builder.QuoteResponseEncoder;

import uk.co.real_logic.artio.builder.Encoder;

import static org.assertj.core.api.Assertions.assertThat;

/// Mirror of `FIXTranslatorRfqTest` exercising [ArtioFixTranslator] —
/// Artio-native message construction (T-0131 closure, zero-QFJ).
@Tag("unit")
class ArtioFixTranslatorRfqTest {

    private static final int INSTRUMENT_ID = 1;
    private static final String QUOTE_REQ_ID = "QR-001";

    @SuppressWarnings("NullAway")
    private ArtioFixTranslator translator;
    private final List<String> rejections = new ArrayList<>();

    @BeforeEach
    void setUp() {
        InMemoryInstrumentService instrumentService = new InMemoryInstrumentService();
        instrumentService.applyInstrumentCreated(
                new Instrument(INSTRUMENT_ID, "AAPL", 1, 0, 0, 1, 0, TradingMode.RFQ,
                        0, 0, false, null, 0, 0, false, false, "DEFAULT", 0, 0),
                Principal.SYSTEM);

        InMemoryMembershipService membershipService = new InMemoryMembershipService();
        membershipService.applyFirmCreated(
                new Firm(1, "firm1", false, false, 0L, 0L), Principal.SYSTEM);
        membershipService.applyAccountCreated(
                new Account(1, 1, "ACCT1", false, 0, 0, 0, 0, 0, 0, 0, 0L, 0L),
                Principal.SYSTEM);

        SessionRegistry sessionRegistry = new SessionRegistry();
        sessionRegistry.register(new SessionRegistry.SessionInfo(
                "MARKET", "CLIENT1", 0, SessionRegistry.SessionType.ORDER_ENTRY,
                Set.of(), true));
        sessionRegistry.bindSessionId(1,
                Objects.requireNonNull(sessionRegistry.get("MARKET", "CLIENT1")));

        MarketStateManager msm = new MarketStateManager();
        msm.open();
        SessionTradingStateCache tc = new SessionTradingStateCache();
        tc.setState(INSTRUMENT_ID, TradingState.CONTINUOUS);

        PreTradeValidator preTradeValidator = new PreTradeValidator(
                instrumentService, new LastTradePriceCache(16), new BestPriceCache(16),
                msm, tc, sessionRegistry,
                new KillSwitchRegistry(),
                membershipService,
                new RateLimitChecker(MessageWeightTable.allOnes(),
                        new FirmTokenBucketRegistry(), false, null, null, null),
                Long.MAX_VALUE, Long.MAX_VALUE, Integer.MAX_VALUE);

        translator = new ArtioFixTranslator(
                instrumentService, membershipService, sessionRegistry,
                new OrderContextStore(), preTradeValidator,
                new ArtioStubMatchingCommandFactory());
    }

    private RfqCommand callQuoteRequest(final Encoder enc) {
        ArtioOutboundTestSupport.EncodedFrame f = ArtioOutboundTestSupport.encode(enc);
        return translator.translateQuoteRequest(
                f.buffer(), f.offset(), f.length(), 1, 0, "CLIENT1", rejectCallback());
    }

    private RfqCommand callQuote(final Encoder enc) {
        ArtioOutboundTestSupport.EncodedFrame f = ArtioOutboundTestSupport.encode(enc);
        return translator.translateQuote(f.buffer(), f.offset(), f.length(), 2, rejectCallback());
    }

    private RfqCommand callQuoteCancel(final Encoder enc) {
        ArtioOutboundTestSupport.EncodedFrame f = ArtioOutboundTestSupport.encode(enc);
        return translator.translateQuoteCancel(f.buffer(), f.offset(), f.length(), 1, rejectCallback());
    }

    private RfqCommand callQuoteResponse(final Encoder enc) {
        ArtioOutboundTestSupport.EncodedFrame f = ArtioOutboundTestSupport.encode(enc);
        return translator.translateQuoteResponse(f.buffer(), f.offset(), f.length(), 3, rejectCallback());
    }

    @Test
    void translateQuoteRequest_happyPath_returnsRfqCommand() {
        QuoteRequestEncoder enc = quoteRequest(QUOTE_REQ_ID, "AAPL", '1', 10L);

        RfqCommand cmd = Objects.requireNonNull(callQuoteRequest(enc));

        assertThat(rejections).isEmpty();
        assertThat(cmd.commandType()).isEqualTo(1);
        assertThat(cmd.instrumentId()).isEqualTo(INSTRUMENT_ID);
        assertThat(cmd.quantity()).isEqualTo(10L);
        assertThat(cmd.rfqId()).isGreaterThan(0L);
    }

    @Test
    void translateQuoteRequest_unknownSymbol_rejectsRequest() {
        QuoteRequestEncoder enc = quoteRequest(QUOTE_REQ_ID, "ZZZZ", '\0', 0L);

        RfqCommand cmd = callQuoteRequest(enc);

        assertThat(cmd).isNull();
        assertThat(rejections).hasSize(1);
        assertThat(rejections.get(0)).contains("Unknown symbol");
    }

    @Test
    void translateQuoteRequest_buySide_setsDomainSideZero() {
        QuoteRequestEncoder enc = quoteRequest(QUOTE_REQ_ID, "AAPL", '1', 5L);

        RfqCommand cmd = Objects.requireNonNull(callQuoteRequest(enc));

        assertThat(cmd.side()).isEqualTo(0);
    }

    @Test
    void translateQuoteRequest_sellSide_setsDomainSideOne() {
        QuoteRequestEncoder enc = quoteRequest("QR-SELL", "AAPL", '2', 5L);

        RfqCommand cmd = Objects.requireNonNull(callQuoteRequest(enc));

        assertThat(cmd.side()).isEqualTo(1);
    }

    @Test
    void translateQuote_happyPath_returnsRfqCommand() {
        long rfqId = seedRfq(QUOTE_REQ_ID);

        QuoteEncoder enc = quote(QUOTE_REQ_ID, "1", "100", "101", 10L, 10L);
        RfqCommand cmd = Objects.requireNonNull(callQuote(enc));

        assertThat(cmd.commandType()).isEqualTo(2);
        assertThat(cmd.rfqId()).isEqualTo(rfqId);
        assertThat(cmd.bidPrice()).isGreaterThan(0L);
        assertThat(cmd.askPrice()).isGreaterThan(0L);
    }

    @Test
    void translateQuote_unknownQuoteReqId_rejectsQuote() {
        QuoteEncoder enc = quote("UNKNOWN-QR", "0", "100", "101", 10L, 10L);

        RfqCommand cmd = callQuote(enc);

        assertThat(cmd).isNull();
        assertThat(rejections).hasSize(1);
        assertThat(rejections.get(0)).contains("Unknown QuoteReqID");
    }

    @Test
    void translateQuoteCancel_happyPath_returnsRfqCommand() {
        seedRfq(QUOTE_REQ_ID);

        QuoteCancelEncoder enc = quoteCancel(QUOTE_REQ_ID);
        RfqCommand cmd = Objects.requireNonNull(callQuoteCancel(enc));

        assertThat(cmd.commandType()).isEqualTo(3);
    }

    @Test
    void translateQuoteCancel_unknownQuoteReqId_rejectsCancel() {
        QuoteCancelEncoder enc = quoteCancel("UNKNOWN-QR");

        RfqCommand cmd = callQuoteCancel(enc);

        assertThat(cmd).isNull();
        assertThat(rejections).hasSize(1);
        assertThat(rejections.get(0)).contains("CANCEL");
    }

    @Test
    void translateQuoteResponse_hitLift_returnsCommandWithEngineZero() {
        long rfqId = seedRfq(QUOTE_REQ_ID);

        QuoteResponseEncoder enc = quoteResponse(QUOTE_REQ_ID, "1", 1);
        RfqCommand cmd = Objects.requireNonNull(callQuoteResponse(enc));

        assertThat(cmd.commandType()).isEqualTo(4);
        assertThat(cmd.rfqId()).isEqualTo(rfqId);
        assertThat(cmd.side()).isEqualTo(0);
    }

    @Test
    void translateQuoteResponse_counter_returnsCommandWithEngineOne() {
        seedRfq(QUOTE_REQ_ID);

        QuoteResponseEncoder enc = quoteResponse(QUOTE_REQ_ID, "2", 2);
        // bidPx (132)
        enc.bidPx(995L, 1);

        RfqCommand cmd = Objects.requireNonNull(callQuoteResponse(enc));

        assertThat(cmd.side()).isEqualTo(1);
        assertThat(cmd.bidPrice()).isGreaterThan(0L);
    }

    @Test
    void translateQuoteResponse_unknownQuoteReqId_rejectsResponse() {
        QuoteResponseEncoder enc = quoteResponse("UNKNOWN-QR", "0", 1);

        RfqCommand cmd = callQuoteResponse(enc);

        assertThat(cmd).isNull();
        assertThat(rejections).hasSize(1);
        assertThat(rejections.get(0)).contains("Unknown QuoteReqID");
    }

    @Test
    void clearRfqMapping_removesMapping_soSubsequentQuoteFails() {
        seedRfq(QUOTE_REQ_ID);
        translator.clearRfqMapping(QUOTE_REQ_ID);

        QuoteEncoder enc = quote(QUOTE_REQ_ID, "0", "100", "101", 10L, 10L);
        RfqCommand cmd = callQuote(enc);

        assertThat(cmd).isNull();
        assertThat(rejections).hasSize(1);
    }

    @Test
    void resolveRfqId_viaNumericEchoBack_succeedsForDealer() {
        long rfqId = seedRfq(QUOTE_REQ_ID);

        QuoteEncoder enc = quote(Long.toString(rfqId), "0", "100", "101", 10L, 10L);
        RfqCommand cmd = Objects.requireNonNull(callQuote(enc));

        assertThat(cmd.rfqId()).isEqualTo(rfqId);
    }

    private long seedRfq(final String quoteReqId) {
        QuoteRequestEncoder enc = quoteRequest(quoteReqId, "AAPL", '1', 5L);
        RfqCommand cmd = Objects.requireNonNull(callQuoteRequest(enc));
        rejections.clear();
        return cmd.rfqId();
    }

    private ArtioFixTranslator.RejectionCallback rejectCallback() {
        return new ArtioFixTranslator.RejectionCallback() {
            @Override public void rejectOrder(final long orderId, final String reason) {
                rejections.add("ORDER:" + reason);
            }
            @Override public void rejectCancel(final String reason) {
                rejections.add("CANCEL:" + reason);
            }
        };
    }

    private static QuoteRequestEncoder quoteRequest(final String quoteReqId, final String symbol,
                                                     final char side, final long qty) {
        QuoteRequestEncoder enc = new QuoteRequestEncoder();
        enc.quoteReqID(quoteReqId);
        QuoteRequestEncoder.RelatedSymGroupEncoder group = enc.relatedSymGroup(1);
        group.instrument().symbol(symbol);
        if (side != '\0') {
            group.side(side);
        }
        if (qty > 0) {
            group.orderQtyData().orderQty(qty, 0);
        }
        return enc;
    }

    private static QuoteEncoder quote(final String quoteReqId, final String quoteId,
                                       final String bidPx, final String askPx,
                                       final long bidSize, final long askSize) {
        QuoteEncoder enc = new QuoteEncoder();
        enc.quoteReqID(quoteReqId);
        enc.quoteID(quoteId);
        enc.bidPx(Long.parseLong(bidPx), 0);
        enc.offerPx(Long.parseLong(askPx), 0);
        enc.bidSize(bidSize, 0);
        enc.offerSize(askSize, 0);
        return enc;
    }

    private static QuoteCancelEncoder quoteCancel(final String quoteReqId) {
        QuoteCancelEncoder enc = new QuoteCancelEncoder();
        enc.quoteReqID(quoteReqId);
        // Required by strict encoder.
        enc.quoteID("0");
        enc.quoteCancelType(1);
        return enc;
    }

    private static QuoteResponseEncoder quoteResponse(final String quoteReqId, final String quoteId,
                                                       final int quoteRespType) {
        QuoteResponseEncoder enc = new QuoteResponseEncoder();
        // Required by strict encoder.
        enc.quoteRespID("0");
        enc.quoteReqID(quoteReqId);
        enc.quoteID(quoteId);
        enc.quoteRespType(quoteRespType);
        return enc;
    }
}
