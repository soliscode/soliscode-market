package com.soliscode.market.session;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Account;
import com.soliscode.market.api.Firm;
import com.soliscode.market.api.InMemoryInstrumentService;
import com.soliscode.market.api.InMemoryMembershipService;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.TradingState;

import quickfix.Message;
import quickfix.field.MsgType;
import quickfix.field.OrderQty;
import quickfix.field.Side;
import quickfix.field.Symbol;

import static org.assertj.core.api.Assertions.assertThat;

/// Mirror of [FIXTranslatorRfqTest] exercising [ArtioFixTranslator].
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

    private RfqCommand callQuoteRequest(final Message msg) {
        ArtioFixTranslatorTestSupport.Frame f = ArtioFixTranslatorTestSupport.toBuffer(msg);
        return translator.translateQuoteRequest(
                f.buffer(), f.offset(), f.length(), 1, 0, "CLIENT1", rejectCallback());
    }

    private RfqCommand callQuote(final Message msg) {
        ArtioFixTranslatorTestSupport.Frame f = ArtioFixTranslatorTestSupport.toBuffer(msg);
        return translator.translateQuote(f.buffer(), f.offset(), f.length(), 2, rejectCallback());
    }

    private RfqCommand callQuoteCancel(final Message msg) {
        ArtioFixTranslatorTestSupport.Frame f = ArtioFixTranslatorTestSupport.toBuffer(msg);
        return translator.translateQuoteCancel(f.buffer(), f.offset(), f.length(), 1, rejectCallback());
    }

    private RfqCommand callQuoteResponse(final Message msg) {
        ArtioFixTranslatorTestSupport.Frame f = ArtioFixTranslatorTestSupport.toBuffer(msg);
        return translator.translateQuoteResponse(f.buffer(), f.offset(), f.length(), 3, rejectCallback());
    }

    @Test
    void translateQuoteRequest_happyPath_returnsRfqCommand() throws Exception {
        Message msg = quoteRequest(QUOTE_REQ_ID, "AAPL", 1, 10.0);

        RfqCommand cmd = Objects.requireNonNull(callQuoteRequest(msg));

        assertThat(rejections).isEmpty();
        assertThat(cmd.commandType()).isEqualTo(1);
        assertThat(cmd.instrumentId()).isEqualTo(INSTRUMENT_ID);
        assertThat(cmd.quantity()).isEqualTo(10L);
        assertThat(cmd.rfqId()).isGreaterThan(0L);
    }

    @Test
    void translateQuoteRequest_unknownSymbol_rejectsRequest() throws Exception {
        Message msg = quoteRequest(QUOTE_REQ_ID, "ZZZZ", 0, 0.0);

        RfqCommand cmd = callQuoteRequest(msg);

        assertThat(cmd).isNull();
        assertThat(rejections).hasSize(1);
        assertThat(rejections.get(0)).contains("Unknown symbol");
    }

    @Test
    void translateQuoteRequest_buySide_setsDomainSideZero() throws Exception {
        Message msg = quoteRequest(QUOTE_REQ_ID, "AAPL", 1, 5.0);

        RfqCommand cmd = Objects.requireNonNull(callQuoteRequest(msg));

        assertThat(cmd.side()).isEqualTo(0);
    }

    @Test
    void translateQuoteRequest_sellSide_setsDomainSideOne() throws Exception {
        Message msg = quoteRequest("QR-SELL", "AAPL", 2, 5.0);

        RfqCommand cmd = Objects.requireNonNull(callQuoteRequest(msg));

        assertThat(cmd.side()).isEqualTo(1);
    }

    @Test
    void translateQuote_happyPath_returnsRfqCommand() throws Exception {
        long rfqId = seedRfq(QUOTE_REQ_ID);

        Message msg = quote(QUOTE_REQ_ID, "1", 100.0, 101.0, 10.0, 10.0);
        RfqCommand cmd = Objects.requireNonNull(callQuote(msg));

        assertThat(cmd.commandType()).isEqualTo(2);
        assertThat(cmd.rfqId()).isEqualTo(rfqId);
        assertThat(cmd.bidPrice()).isGreaterThan(0L);
        assertThat(cmd.askPrice()).isGreaterThan(0L);
    }

    @Test
    void translateQuote_unknownQuoteReqId_rejectsQuote() throws Exception {
        Message msg = quote("UNKNOWN-QR", "0", 100.0, 101.0, 10.0, 10.0);

        RfqCommand cmd = callQuote(msg);

        assertThat(cmd).isNull();
        assertThat(rejections).hasSize(1);
        assertThat(rejections.get(0)).contains("Unknown QuoteReqID");
    }

    @Test
    void translateQuoteCancel_happyPath_returnsRfqCommand() throws Exception {
        seedRfq(QUOTE_REQ_ID);

        Message msg = quoteCancel(QUOTE_REQ_ID);
        RfqCommand cmd = Objects.requireNonNull(callQuoteCancel(msg));

        assertThat(cmd.commandType()).isEqualTo(3);
    }

    @Test
    void translateQuoteCancel_unknownQuoteReqId_rejectsCancel() throws Exception {
        Message msg = quoteCancel("UNKNOWN-QR");

        RfqCommand cmd = callQuoteCancel(msg);

        assertThat(cmd).isNull();
        assertThat(rejections).hasSize(1);
        assertThat(rejections.get(0)).contains("CANCEL");
    }

    @Test
    void translateQuoteResponse_hitLift_returnsCommandWithEngineZero() throws Exception {
        long rfqId = seedRfq(QUOTE_REQ_ID);

        Message msg = quoteResponse(QUOTE_REQ_ID, "1", 1);
        RfqCommand cmd = Objects.requireNonNull(callQuoteResponse(msg));

        assertThat(cmd.commandType()).isEqualTo(4);
        assertThat(cmd.rfqId()).isEqualTo(rfqId);
        assertThat(cmd.side()).isEqualTo(0);
    }

    @Test
    void translateQuoteResponse_counter_returnsCommandWithEngineOne() throws Exception {
        seedRfq(QUOTE_REQ_ID);

        Message msg = quoteResponse(QUOTE_REQ_ID, "2", 2);
        msg.setDecimal(132, new BigDecimal("99.5"));

        RfqCommand cmd = Objects.requireNonNull(callQuoteResponse(msg));

        assertThat(cmd.side()).isEqualTo(1);
        assertThat(cmd.bidPrice()).isGreaterThan(0L);
    }

    @Test
    void translateQuoteResponse_unknownQuoteReqId_rejectsResponse() throws Exception {
        Message msg = quoteResponse("UNKNOWN-QR", "0", 1);

        RfqCommand cmd = callQuoteResponse(msg);

        assertThat(cmd).isNull();
        assertThat(rejections).hasSize(1);
        assertThat(rejections.get(0)).contains("Unknown QuoteReqID");
    }

    @Test
    void clearRfqMapping_removesMapping_soSubsequentQuoteFails() throws Exception {
        seedRfq(QUOTE_REQ_ID);
        translator.clearRfqMapping(QUOTE_REQ_ID);

        Message msg = quote(QUOTE_REQ_ID, "0", 100.0, 101.0, 10.0, 10.0);
        RfqCommand cmd = callQuote(msg);

        assertThat(cmd).isNull();
        assertThat(rejections).hasSize(1);
    }

    @Test
    void resolveRfqId_viaNumericEchoBack_succeedsForDealer() throws Exception {
        long rfqId = seedRfq(QUOTE_REQ_ID);

        Message msg = quote(Long.toString(rfqId), "0", 100.0, 101.0, 10.0, 10.0);
        RfqCommand cmd = Objects.requireNonNull(callQuote(msg));

        assertThat(cmd.rfqId()).isEqualTo(rfqId);
    }

    private long seedRfq(final String quoteReqId) throws Exception {
        Message msg = quoteRequest(quoteReqId, "AAPL", 0, 5.0);
        RfqCommand cmd = Objects.requireNonNull(callQuoteRequest(msg));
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

    private static Message quoteRequest(final String quoteReqId, final String symbol,
                                        final int side, final double qty) throws Exception {
        Message msg = new Message();
        msg.getHeader().setString(MsgType.FIELD, "R");
        msg.setString(131, quoteReqId);
        msg.setString(Symbol.FIELD, symbol);
        if (side > 0) {
            msg.setInt(Side.FIELD, side);
        }
        if (qty > 0) {
            msg.setDouble(OrderQty.FIELD, qty);
        }
        return msg;
    }

    private static Message quote(final String quoteReqId, final String quoteId,
                                 final double bidPx, final double askPx,
                                 final double bidSize, final double askSize) throws Exception {
        Message msg = new Message();
        msg.getHeader().setString(MsgType.FIELD, "S");
        msg.setString(131, quoteReqId);
        msg.setString(117, quoteId);
        msg.setDecimal(132, new BigDecimal(bidPx));
        msg.setDecimal(133, new BigDecimal(askPx));
        msg.setDouble(134, bidSize);
        msg.setDouble(135, askSize);
        return msg;
    }

    private static Message quoteCancel(final String quoteReqId) throws Exception {
        Message msg = new Message();
        msg.getHeader().setString(MsgType.FIELD, "Z");
        msg.setString(131, quoteReqId);
        return msg;
    }

    private static Message quoteResponse(final String quoteReqId, final String quoteId,
                                         final int quoteRespType) throws Exception {
        Message msg = new Message();
        msg.getHeader().setString(MsgType.FIELD, "AJ");
        msg.setString(131, quoteReqId);
        msg.setString(117, quoteId);
        msg.setInt(694, quoteRespType);
        return msg;
    }
}
