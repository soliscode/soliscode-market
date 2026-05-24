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
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.TradingState;

import quickfix.Message;
import quickfix.field.ClOrdID;
import quickfix.field.HandlInst;
import quickfix.field.MsgType;
import quickfix.field.OrdType;
import quickfix.field.OrderQty;
import quickfix.field.OrigClOrdID;
import quickfix.field.Price;
import quickfix.field.Side;
import quickfix.field.StopPx;
import quickfix.field.Symbol;
import quickfix.field.TimeInForce;

import static org.assertj.core.api.Assertions.assertThat;

/// Mirror of [FIXTranslatorNewOrderTest] exercising [ArtioFixTranslator].
/// Same scenarios, same fixtures (QFJ message builders), only the
/// translator's underlying decoder changes — verifies the Artio-side
/// translator produces identical [MatchingCommand]s + rejection
/// outcomes for the same FIX bytes.
@Tag("unit")
class ArtioFixTranslatorNewOrderTest {

    private InMemoryInstrumentService instrumentService;
    private OrderContextStore orderContextStore;
    private ArtioFixTranslator translator;
    @SuppressWarnings("NullAway")
    private StubMatchingCommandFactory commandFactory;
    private List<String> rejections;

    @BeforeEach
    void setUp() {
        instrumentService = new InMemoryInstrumentService();
        instrumentService.applyInstrumentCreated(
                new Instrument(1, "AAPL", 1, 0, 0, 1, 0, TradingMode.ORDER,
                        0, 0, false, null, 0, 0, false, false, "DEFAULT", 0, 0),
                Principal.SYSTEM);

        InMemoryMembershipService membershipService = new InMemoryMembershipService();
        membershipService.applyFirmCreated(
                new Firm(1, "firm1", false, false, 0L, 0L),
                Principal.SYSTEM);
        membershipService.applyAccountCreated(
                new Account(1, 1, "ACCT1", false,
                        0, 0, 0, 0, 0, 0, 0, 0L, 0L),
                Principal.SYSTEM);

        SessionRegistry sessionRegistry = new SessionRegistry();
        sessionRegistry.register(new SessionRegistry.SessionInfo(
                "MARKET", "CLIENT1", 0, SessionRegistry.SessionType.ORDER_ENTRY,
                Set.of(), true));
        sessionRegistry.bindSessionId(1, Objects.requireNonNull(sessionRegistry.get("MARKET", "CLIENT1")));

        orderContextStore = new OrderContextStore();

        MarketStateManager msm = new MarketStateManager();
        msm.open();
        SessionTradingStateCache tc = new SessionTradingStateCache();
        tc.setState(1, TradingState.CONTINUOUS);

        PreTradeValidator preTradeValidator = new PreTradeValidator(
                instrumentService, new LastTradePriceCache(16), new BestPriceCache(16),
                msm, tc, sessionRegistry,
                new KillSwitchRegistry(),
                membershipService,
                new RateLimitChecker(MessageWeightTable.allOnes(),
                        new FirmTokenBucketRegistry(), false, null, null, null),
                Long.MAX_VALUE, Long.MAX_VALUE, Integer.MAX_VALUE);

        commandFactory = new StubMatchingCommandFactory();
        translator = new ArtioFixTranslator(
                instrumentService, membershipService, sessionRegistry,
                orderContextStore, preTradeValidator, commandFactory);

        rejections = new ArrayList<>();
    }

    @Test
    void translateNewOrder_happyPath_returnsMatchingCommand() throws Exception {
        Message nos = buildNos("C-001", "AAPL", 1 /*Buy*/, 2 /*Limit*/, 100.0, 10.0);

        ArtioFixTranslatorTestSupport.Frame f = ArtioFixTranslatorTestSupport.toBuffer(nos);
        MatchingCommand cmd = Objects.requireNonNull(translator.translateNewOrder(
                f.buffer(), f.offset(), f.length(),
                1, 1L, 0, "CLIENT1", 0, null, rejectCallback()));

        assertThat(rejections).isEmpty();
        assertThat(cmd.side()).isEqualTo(0);
        assertThat(cmd.quantity()).isEqualTo(100L);
        assertThat(cmd.instrumentId()).isEqualTo(1);
    }

    @Test
    void translateNewOrder_unknownSymbol_rejectsOrder() throws Exception {
        Message nos = buildNos("C-002", "ZZZZ", 1, 2, 100.0, 10.0);

        ArtioFixTranslatorTestSupport.Frame f = ArtioFixTranslatorTestSupport.toBuffer(nos);
        MatchingCommand cmd = translator.translateNewOrder(
                f.buffer(), f.offset(), f.length(),
                1, 2L, 0, "CLIENT1", 0, null, rejectCallback());

        assertThat(cmd).isNull();
        assertThat(rejections).hasSize(1);
        assertThat(rejections.get(0)).contains("Unknown symbol");
    }

    @Test
    void translateNewOrder_handlInstNotOne_rejectsOrder() throws Exception {
        Message nos = buildNos("C-003", "AAPL", 1, 2, 100.0, 10.0);
        nos.setInt(HandlInst.FIELD, 2);

        ArtioFixTranslatorTestSupport.Frame f = ArtioFixTranslatorTestSupport.toBuffer(nos);
        MatchingCommand cmd = translator.translateNewOrder(
                f.buffer(), f.offset(), f.length(),
                1, 3L, 0, "CLIENT1", 0, null, rejectCallback());

        assertThat(cmd).isNull();
        assertThat(rejections).hasSize(1);
        assertThat(rejections.get(0)).contains("HandlInst");
    }

    @Test
    void translateNewOrder_stopIoc_rejectsOrder() throws Exception {
        Message nos = buildNosWithTif("C-004", "AAPL", 1, 3, 3, 0.0, 10.0);
        nos.setDecimal(StopPx.FIELD, new BigDecimal("9.5"));

        ArtioFixTranslatorTestSupport.Frame f = ArtioFixTranslatorTestSupport.toBuffer(nos);
        MatchingCommand cmd = translator.translateNewOrder(
                f.buffer(), f.offset(), f.length(),
                1, 4L, 0, "CLIENT1", 0, null, rejectCallback());

        assertThat(cmd).isNull();
        assertThat(rejections).hasSize(1);
        assertThat(rejections.get(0)).contains("Stop orders may not be IOC or FOK");
    }

    @Test
    void translateNewOrder_stopFok_rejectsOrder() throws Exception {
        Message nos = buildNosWithTif("C-005", "AAPL", 1, 3, 4, 0.0, 10.0);
        nos.setDecimal(StopPx.FIELD, new BigDecimal("9.5"));

        ArtioFixTranslatorTestSupport.Frame f = ArtioFixTranslatorTestSupport.toBuffer(nos);
        MatchingCommand cmd = translator.translateNewOrder(
                f.buffer(), f.offset(), f.length(),
                1, 5L, 0, "CLIENT1", 0, null, rejectCallback());

        assertThat(cmd).isNull();
        assertThat(rejections).hasSize(1);
    }

    @Test
    void translateNewOrder_duplicateClOrdId_rejectsOrder() throws Exception {
        Message nos1 = buildNos("C-006", "AAPL", 1, 2, 100.0, 10.0);
        ArtioFixTranslatorTestSupport.Frame f1 = ArtioFixTranslatorTestSupport.toBuffer(nos1);
        translator.translateNewOrder(f1.buffer(), f1.offset(), f1.length(),
                1, 6L, 0, "CLIENT1", 0, null, rejectCallback());
        rejections.clear();

        Message nos2 = buildNos("C-006", "AAPL", 1, 2, 50.0, 10.0);
        ArtioFixTranslatorTestSupport.Frame f2 = ArtioFixTranslatorTestSupport.toBuffer(nos2);
        MatchingCommand cmd = translator.translateNewOrder(
                f2.buffer(), f2.offset(), f2.length(),
                1, 7L, 0, "CLIENT1", 0, null, rejectCallback());

        assertThat(cmd).isNull();
        assertThat(rejections).hasSize(1);
        assertThat(rejections.get(0)).contains("Duplicate ClOrdID");
    }

    @Test
    void translateNewOrder_sellSide_setsDomainSideToOne() throws Exception {
        Message nos = buildNos("C-007", "AAPL", 2, 2, 100.0, 10.0);

        ArtioFixTranslatorTestSupport.Frame f = ArtioFixTranslatorTestSupport.toBuffer(nos);
        MatchingCommand cmd = Objects.requireNonNull(translator.translateNewOrder(
                f.buffer(), f.offset(), f.length(),
                1, 8L, 0, "CLIENT1", 0, null, rejectCallback()));

        assertThat(cmd.side()).isEqualTo(1);
    }

    @Test
    void translateNewOrder_marketOrder_returnsCommand() throws Exception {
        Message nos = buildNos("C-008", "AAPL", 1, 1, 0.0, 10.0);

        ArtioFixTranslatorTestSupport.Frame f = ArtioFixTranslatorTestSupport.toBuffer(nos);
        MatchingCommand cmd = translator.translateNewOrder(
                f.buffer(), f.offset(), f.length(),
                1, 9L, 0, "CLIENT1", 0, null, rejectCallback());

        assertThat(cmd).isNotNull();
    }

    @Test
    void translateCancel_unknownOrigClOrdId_rejectsCancel() throws Exception {
        Message ocr = buildCancel("C-001", "C-UNKNOWN", "AAPL");

        ArtioFixTranslatorTestSupport.Frame f = ArtioFixTranslatorTestSupport.toBuffer(ocr);
        MatchingCommand cmd = translator.translateCancel(
                f.buffer(), f.offset(), f.length(), 1, rejectCallback());

        assertThat(cmd).isNull();
        assertThat(rejections).hasSize(1);
        assertThat(rejections.get(0)).contains("Unknown OrigClOrdID");
    }

    @Test
    void translateCancel_symbolMismatch_rejectsCancel() throws Exception {
        seedOrder(10L, "C-010", "AAPL", 100L);

        Message ocr = buildCancel("C-010-CANCEL", "C-010", "MSFT");
        ArtioFixTranslatorTestSupport.Frame f = ArtioFixTranslatorTestSupport.toBuffer(ocr);
        MatchingCommand cmd = translator.translateCancel(
                f.buffer(), f.offset(), f.length(), 1, rejectCallback());

        assertThat(cmd).isNull();
        assertThat(rejections.get(0)).contains("Symbol mismatch");
    }

    @Test
    void translateCancel_validCancel_returnsCommand() throws Exception {
        seedOrder(11L, "C-011", "AAPL", 100L);

        Message ocr = buildCancel("C-011-CANCEL", "C-011", "AAPL");
        ArtioFixTranslatorTestSupport.Frame f = ArtioFixTranslatorTestSupport.toBuffer(ocr);
        MatchingCommand cmd = Objects.requireNonNull(translator.translateCancel(
                f.buffer(), f.offset(), f.length(), 1, rejectCallback()));

        assertThat(cmd.commandType()).isEqualTo(2);
        assertThat(cmd.orderId()).isEqualTo(11L);
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private ArtioFixTranslator.RejectionCallback rejectCallback() {
        return new ArtioFixTranslator.RejectionCallback() {
            @Override
            public void rejectOrder(final long orderId, final String reason) {
                rejections.add("ORDER:" + reason);
            }
            @Override
            public void rejectCancel(final String reason) {
                rejections.add("CANCEL:" + reason);
            }
        };
    }

    private static Message buildNos(final String clOrdId, final String symbol, final int side,
                                     final int ordType, final double qty, final double price) throws Exception {
        return buildNosWithTif(clOrdId, symbol, side, ordType, 0, qty, price);
    }

    private static Message buildNosWithTif(final String clOrdId, final String symbol, final int side,
                                            final int ordType, final int tif, final double qty,
                                            final double price) throws Exception {
        Message msg = new Message();
        msg.getHeader().setString(MsgType.FIELD, "D");
        msg.setString(ClOrdID.FIELD, clOrdId);
        msg.setString(Symbol.FIELD, symbol);
        msg.setInt(Side.FIELD, side);
        msg.setInt(OrdType.FIELD, ordType);
        msg.setInt(TimeInForce.FIELD, tif);
        msg.setDouble(OrderQty.FIELD, qty);
        if (price > 0) {
            msg.setDecimal(Price.FIELD, new BigDecimal(price));
        }
        return msg;
    }

    private static Message buildCancel(final String clOrdId, final String origClOrdId, final String symbol)
            throws Exception {
        Message msg = new Message();
        msg.getHeader().setString(MsgType.FIELD, "F");
        msg.setString(ClOrdID.FIELD, clOrdId);
        msg.setString(OrigClOrdID.FIELD, origClOrdId);
        msg.setString(Symbol.FIELD, symbol);
        msg.setInt(Side.FIELD, 1);
        return msg;
    }

    private void seedOrder(final long orderId, final String clOrdId, final String symbol, final long qty) {
        OrderContext immutable = new OrderContext(
                orderId, clOrdId, 1, 1,
                0, 0, 0, 10_000L, qty, 0L, 0L, 0, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        MutableOrderContext ctx = new MutableOrderContext(immutable, symbol, null);
        orderContextStore.put(ctx);
    }

    private static final class StubMatchingCommandFactory
            implements ArtioFixTranslator.MatchingCommandFactory {
        @Override
        public MatchingCommand newOrder(final int sessionId, final int instrumentId, final long orderId,
                final int side, final int orderType, final int accountId, final int firmId,
                final long price, final long stopPrice, final long qty, final long displayQty,
                final long minQty, final int timeInForce, final long receiptTimestampNs, final String clOrdId,
                final byte pegType, final int pegOffset, final long pegLimitPrice, final int execInstFlags) {
            return cmd(1, sessionId, instrumentId, orderId, side, orderType, price, qty);
        }

        @Override
        public MatchingCommand cancel(final int sessionId, final int instrumentId, final long orderId) {
            return cmd(2, sessionId, instrumentId, orderId, 0, 0, 0, 0);
        }

        @Override
        public MatchingCommand cancelReplace(final int sessionId, final int instrumentId, final long orderId,
                final int side, final int orderType, final int accountId, final int firmId,
                final long price, final long stopPrice, final long qty, final long displayQty,
                final long minQty, final int timeInForce, final long receiptTimestampNs, final String clOrdId,
                final byte pegType, final int pegOffset, final long pegLimitPrice, final int execInstFlags) {
            return cmd(3, sessionId, instrumentId, orderId, side, orderType, price, qty);
        }

        private MatchingCommand cmd(final int type, final int sid, final int instrId, final long ordId,
                                     final int side, final int ot, final long price, final long qty) {
            return new MatchingCommand() {
                @Override public int commandType()          { return type; }
                @Override public int sessionId()            { return sid; }
                @Override public int instrumentId()         { return instrId; }
                @Override public long orderId()             { return ordId; }
                @Override public int side()                 { return side; }
                @Override public int orderType()            { return ot; }
                @Override public int accountId()            { return 0; }
                @Override public int firmId()               { return 0; }
                @Override public long price()               { return price; }
                @Override public long stopPrice()           { return 0; }
                @Override public long quantity()            { return qty; }
                @Override public long displayQuantity()     { return 0; }
                @Override public long minQuantity()         { return 0; }
                @Override public long receiptTimestampNs()  { return 0; }
                @Override public String clOrdId()           { return ""; }
            };
        }
    }
}
