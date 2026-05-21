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
import com.soliscode.market.api.MatchingCommand;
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

/// Tests for `FIXTranslator` RFQ translation methods:
/// `translateQuoteRequest`, `translateQuote`, `translateQuoteCancel`,
/// `translateQuoteResponse`, `resolveRfqId`, and `clearRfqMapping`.
@Tag("unit")
class FIXTranslatorRfqTest {

    private static final int INSTRUMENT_ID = 1;
    private static final String QUOTE_REQ_ID = "QR-001";

    @SuppressWarnings("NullAway")
    private FIXTranslator translator;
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

        translator = new FIXTranslator(
                instrumentService, membershipService, sessionRegistry,
                new OrderContextStore(), preTradeValidator, new StubMatchingCommandFactory());
    }

    @Test
    void translateQuoteRequest_happyPath_returnsRfqCommand() throws Exception {
        Message msg = quoteRequest(QUOTE_REQ_ID, "AAPL", 1, 10.0);

        RfqCommand cmd = Objects.requireNonNull(
                translator.translateQuoteRequest(msg, 1, 0, "CLIENT1", rejectCallback()));

        assertThat(rejections).isEmpty();
        assertThat(cmd.commandType()).isEqualTo(1);
        assertThat(cmd.instrumentId()).isEqualTo(INSTRUMENT_ID);
        assertThat(cmd.quantity()).isEqualTo(10L);
        assertThat(cmd.rfqId()).isGreaterThan(0L);
    }

    @Test
    void translateQuoteRequest_unknownSymbol_rejectsRequest() throws Exception {
        Message msg = quoteRequest(QUOTE_REQ_ID, "ZZZZ", 0, 0.0);

        RfqCommand cmd = translator.translateQuoteRequest(msg, 1, 0, "CLIENT1", rejectCallback());

        assertThat(cmd).isNull();
        assertThat(rejections).hasSize(1);
        assertThat(rejections.get(0)).contains("Unknown symbol");
    }

    @Test
    void translateQuoteRequest_buySide_setsDomainSideZero() throws Exception {
        Message msg = quoteRequest(QUOTE_REQ_ID, "AAPL", 1 /* FIX Buy */, 5.0);

        RfqCommand cmd = Objects.requireNonNull(
                translator.translateQuoteRequest(msg, 1, 0, "CLIENT1", rejectCallback()));

        assertThat(cmd.side()).isEqualTo(0); // Buy → 0
    }

    @Test
    void translateQuoteRequest_sellSide_setsDomainSideOne() throws Exception {
        Message msg = quoteRequest("QR-SELL", "AAPL", 2 /* FIX Sell */, 5.0);

        RfqCommand cmd = Objects.requireNonNull(
                translator.translateQuoteRequest(msg, 1, 0, "CLIENT1", rejectCallback()));

        assertThat(cmd.side()).isEqualTo(1); // Sell → 1
    }

    @Test
    void translateQuote_happyPath_returnsRfqCommand() throws Exception {
        long rfqId = seedRfq(QUOTE_REQ_ID);

        Message msg = quote(QUOTE_REQ_ID, "1", 100.0, 101.0, 10.0, 10.0);
        RfqCommand cmd = Objects.requireNonNull(translator.translateQuote(msg, 2, rejectCallback()));

        assertThat(cmd.commandType()).isEqualTo(2);
        assertThat(cmd.rfqId()).isEqualTo(rfqId);
        assertThat(cmd.bidPrice()).isGreaterThan(0L);
        assertThat(cmd.askPrice()).isGreaterThan(0L);
    }

    @Test
    void translateQuote_unknownQuoteReqId_rejectsQuote() throws Exception {
        Message msg = quote("UNKNOWN-QR", "0", 100.0, 101.0, 10.0, 10.0);

        RfqCommand cmd = translator.translateQuote(msg, 2, rejectCallback());

        assertThat(cmd).isNull();
        assertThat(rejections).hasSize(1);
        assertThat(rejections.get(0)).contains("Unknown QuoteReqID");
    }

    @Test
    void translateQuoteCancel_happyPath_returnsRfqCommand() throws Exception {
        seedRfq(QUOTE_REQ_ID);

        Message msg = quoteCancel(QUOTE_REQ_ID);
        RfqCommand cmd = Objects.requireNonNull(translator.translateQuoteCancel(msg, 1, rejectCallback()));

        assertThat(cmd.commandType()).isEqualTo(3);
    }

    @Test
    void translateQuoteCancel_unknownQuoteReqId_rejectsCancel() throws Exception {
        Message msg = quoteCancel("UNKNOWN-QR");

        RfqCommand cmd = translator.translateQuoteCancel(msg, 1, rejectCallback());

        assertThat(cmd).isNull();
        assertThat(rejections).hasSize(1);
        assertThat(rejections.get(0)).contains("CANCEL");
    }

    @Test
    void translateQuoteResponse_hitLift_returnsCommandWithEngineZero() throws Exception {
        long rfqId = seedRfq(QUOTE_REQ_ID);

        Message msg = quoteResponse(QUOTE_REQ_ID, "1", 1 /* FIX Hit/Lift */);
        RfqCommand cmd = Objects.requireNonNull(translator.translateQuoteResponse(msg, 3, rejectCallback()));

        assertThat(cmd.commandType()).isEqualTo(4);
        assertThat(cmd.rfqId()).isEqualTo(rfqId);
        assertThat(cmd.side()).isEqualTo(0); // FIX 1=Hit/Lift → engine 0=HIT_LIFT
    }

    @Test
    void translateQuoteResponse_counter_returnsCommandWithEngineOne() throws Exception {
        seedRfq(QUOTE_REQ_ID);

        Message msg = quoteResponse(QUOTE_REQ_ID, "2", 2 /* FIX Counter */);
        msg.setDecimal(132, new BigDecimal("99.5")); // BidPx

        RfqCommand cmd = Objects.requireNonNull(translator.translateQuoteResponse(msg, 3, rejectCallback()));

        assertThat(cmd.side()).isEqualTo(1); // FIX 2=Counter → engine 1=COUNTER
        assertThat(cmd.bidPrice()).isGreaterThan(0L);
    }

    @Test
    void translateQuoteResponse_unknownQuoteReqId_rejectsResponse() throws Exception {
        Message msg = quoteResponse("UNKNOWN-QR", "0", 1);

        RfqCommand cmd = translator.translateQuoteResponse(msg, 3, rejectCallback());

        assertThat(cmd).isNull();
        assertThat(rejections).hasSize(1);
        assertThat(rejections.get(0)).contains("Unknown QuoteReqID");
    }

    @Test
    void clearRfqMapping_removesMapping_soSubsequentQuoteFails() throws Exception {
        seedRfq(QUOTE_REQ_ID);
        translator.clearRfqMapping(QUOTE_REQ_ID);

        Message msg = quote(QUOTE_REQ_ID, "0", 100.0, 101.0, 10.0, 10.0);
        RfqCommand cmd = translator.translateQuote(msg, 2, rejectCallback());

        assertThat(cmd).isNull();
        assertThat(rejections).hasSize(1);
    }

    @Test
    void resolveRfqId_viaNumericEchoBack_succeedsForDealer() throws Exception {
        // Dealer receives rfqId from server broadcast and echoes it back as numeric string
        long rfqId = seedRfq(QUOTE_REQ_ID);

        Message msg = quote(Long.toString(rfqId), "0", 100.0, 101.0, 10.0, 10.0);
        RfqCommand cmd = Objects.requireNonNull(
                translator.translateQuote(msg, 2, rejectCallback()));

        assertThat(cmd.rfqId()).isEqualTo(rfqId);
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private long seedRfq(final String quoteReqId) throws Exception {
        Message msg = quoteRequest(quoteReqId, "AAPL", 0, 5.0);
        RfqCommand cmd = Objects.requireNonNull(
                translator.translateQuoteRequest(msg, 1, 0, "CLIENT1", rejectCallback()));
        rejections.clear();
        return cmd.rfqId();
    }

    private FIXTranslator.RejectionCallback rejectCallback() {
        return new FIXTranslator.RejectionCallback() {
            @Override public void rejectOrder(final Message original, final long orderId, final String reason) {
                rejections.add("ORDER:" + reason);
            }
            @Override public void rejectCancel(final Message original, final String reason) {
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

    private static final class StubMatchingCommandFactory
            implements FIXTranslator.MatchingCommandFactory {
        @Override
        public MatchingCommand newOrder(final int sessionId, final int instrumentId, final long orderId,
                final int side, final int orderType, final int accountId, final int firmId,
                final long price, final long stopPrice, final long qty, final long displayQty,
                final long minQty, final int timeInForce, final long receiptTimestampNs, final String clOrdId,
                final byte pegType, final int pegOffset, final long pegLimitPrice, final int execInstFlags) {
            throw new UnsupportedOperationException();
        }

        @Override
        public MatchingCommand cancel(final int sessionId, final int instrumentId, final long orderId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public MatchingCommand cancelReplace(final int sessionId, final int instrumentId, final long orderId,
                final int side, final int orderType, final int accountId, final int firmId,
                final long price, final long stopPrice, final long qty, final long displayQty,
                final long minQty, final int timeInForce, final long receiptTimestampNs, final String clOrdId,
                final byte pegType, final int pegOffset, final long pegLimitPrice, final int execInstFlags) {
            throw new UnsupportedOperationException();
        }
    }
}
