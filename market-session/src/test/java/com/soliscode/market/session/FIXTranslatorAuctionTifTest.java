package com.soliscode.market.session;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Firm;
import com.soliscode.market.api.InMemoryInstrumentService;
import com.soliscode.market.api.InMemoryMembershipService;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.TradingState;

import quickfix.Message;
import quickfix.field.ClOrdID;
import quickfix.field.MsgType;
import quickfix.field.OrdRejReason;
import quickfix.field.OrdType;
import quickfix.field.OrderQty;
import quickfix.field.Price;
import quickfix.field.Side;
import quickfix.field.Symbol;
import quickfix.field.TimeInForce;

import static org.assertj.core.api.Assertions.assertThat;

/// Feature 035 (Chunk 3): FIXTranslator auction TIF / OrdType decoding.
@Tag("unit")
class FIXTranslatorAuctionTifTest {

    private FIXTranslator translator;
    private SessionTradingStateCache tradingStateCache;
    private List<RejectRecord> rejections;

    @BeforeEach
    void setUp() {
        InMemoryInstrumentService instrumentService = new InMemoryInstrumentService();
        instrumentService.applyInstrumentCreated(
                new Instrument(1, "AAPL", 1, 0, 0, 1, 0, TradingMode.ORDER,
                        0, 0, false, null, 0, 0, false, false, "DEFAULT", 0, 0),
                Principal.SYSTEM);

        InMemoryMembershipService membershipService = new InMemoryMembershipService();
        membershipService.applyFirmCreated(
                new Firm(1, "firm1", false, false, 0L, 0L),
                Principal.SYSTEM);

        SessionRegistry sessionRegistry = new SessionRegistry();
        sessionRegistry.register(new SessionRegistry.SessionInfo(
                "MARKET", "CLIENT1", 0, SessionRegistry.SessionType.ORDER_ENTRY,
                Set.of(), true));
        sessionRegistry.bindSessionId(1,
                Objects.requireNonNull(sessionRegistry.get("MARKET", "CLIENT1")));

        OrderContextStore orderContextStore = new OrderContextStore();

        MarketStateManager msm = new MarketStateManager();
        msm.open();
        tradingStateCache = new SessionTradingStateCache();
        // PRE_OPEN so the STRICT phase-acceptance gate accepts MOO/LOO;
        // for MOC/LOC test cases we override the cache state below.
        tradingStateCache.setState(1, TradingState.PRE_OPEN);

        PreTradeValidator preTradeValidator = new PreTradeValidator(
                instrumentService, new LastTradePriceCache(16), new BestPriceCache(16),
                msm, tradingStateCache, sessionRegistry,
                new KillSwitchRegistry(),
                membershipService,
                new RateLimitChecker(MessageWeightTable.allOnes(),
                        new FirmTokenBucketRegistry(), false, null, null, null),
                Long.MAX_VALUE, Long.MAX_VALUE, Integer.MAX_VALUE);

        translator = new FIXTranslator(
                instrumentService, membershipService, sessionRegistry,
                orderContextStore, preTradeValidator, new EchoCommandFactory());

        rejections = new ArrayList<>();
    }

    @Test
    void should_decodeMoo_when_legacyOrdTypeM_andTifOpg() throws Exception {
        Message nos = buildAuctionNos("M-001", "AAPL", 1 /*Buy*/, 'M', 2 /*OPG*/, 100.0, 0.0);

        MatchingCommand cmd = Objects.requireNonNull(translator.translateNewOrder(
                nos, 1, 1L, 0, "CLIENT1", 0, null, rejectCallback()));

        assertThat(rejections).isEmpty();
        assertThat(cmd.orderType()).isEqualTo(OrderType.MOO.wireValue());
    }

    @Test
    void should_decodeMoo_when_modernOrdType1_andTifOpg() throws Exception {
        Message nos = buildAuctionNos("M-002", "AAPL", 1, 1 /*MARKET*/, 2 /*OPG*/, 100.0, 0.0);

        MatchingCommand cmd = Objects.requireNonNull(translator.translateNewOrder(
                nos, 1, 2L, 0, "CLIENT1", 0, null, rejectCallback()));

        assertThat(rejections).isEmpty();
        assertThat(cmd.orderType()).isEqualTo(OrderType.MOO.wireValue());
    }

    @Test
    void should_decodeLoo_when_modernOrdType2_andTifOpg() throws Exception {
        Message nos = buildAuctionNos("M-003", "AAPL", 1, 2 /*LIMIT*/, 2 /*OPG*/, 100.0, 50.0);

        MatchingCommand cmd = Objects.requireNonNull(translator.translateNewOrder(
                nos, 1, 3L, 0, "CLIENT1", 0, null, rejectCallback()));

        assertThat(rejections).isEmpty();
        assertThat(cmd.orderType()).isEqualTo(OrderType.LOO.wireValue());
    }

    @Test
    void should_decodeMoc_when_legacyOrdTypeC_andTifClo() throws Exception {
        tradingStateCache.setState(1, TradingState.PRE_CLOSE);
        Message nos = buildAuctionNos("M-004", "AAPL", 1, 'C', 5 /*CLO*/, 100.0, 0.0);

        MatchingCommand cmd = Objects.requireNonNull(translator.translateNewOrder(
                nos, 1, 4L, 0, "CLIENT1", 0, null, rejectCallback()));

        assertThat(rejections).isEmpty();
        assertThat(cmd.orderType()).isEqualTo(OrderType.MOC.wireValue());
    }

    @Test
    void should_decodeMoc_when_modernOrdType1_andTifClo() throws Exception {
        tradingStateCache.setState(1, TradingState.PRE_CLOSE);
        Message nos = buildAuctionNos("M-005", "AAPL", 1, 1 /*MARKET*/, 5 /*CLO*/, 100.0, 0.0);

        MatchingCommand cmd = Objects.requireNonNull(translator.translateNewOrder(
                nos, 1, 5L, 0, "CLIENT1", 0, null, rejectCallback()));

        assertThat(rejections).isEmpty();
        assertThat(cmd.orderType()).isEqualTo(OrderType.MOC.wireValue());
    }

    @Test
    void should_decodeLoc_when_modernOrdType2_andTifClo() throws Exception {
        tradingStateCache.setState(1, TradingState.PRE_CLOSE);
        Message nos = buildAuctionNos("M-006", "AAPL", 1, 2 /*LIMIT*/, 5 /*CLO*/, 100.0, 50.0);

        MatchingCommand cmd = Objects.requireNonNull(translator.translateNewOrder(
                nos, 1, 6L, 0, "CLIENT1", 0, null, rejectCallback()));

        assertThat(rejections).isEmpty();
        assertThat(cmd.orderType()).isEqualTo(OrderType.LOC.wireValue());
    }

    @Test
    void should_rejectAtTranslator_when_legacyOrdTypeMWithoutTif() throws Exception {
        // OrdType='M' with TIF=DAY (0) — coherence violation: 'M' must
        // pair with TIF=OPG (2).
        Message nos = buildAuctionNos("M-007", "AAPL", 1, 'M', 0 /*DAY*/, 100.0, 0.0);

        MatchingCommand cmd = translator.translateNewOrder(
                nos, 1, 7L, 0, "CLIENT1", 0, null, rejectCallback());

        assertThat(cmd).isNull();
        assertThat(rejections).hasSize(1);
        assertThat(rejections.get(0).reason).isEqualTo(
                OrdRejReason.UNSUPPORTED_ORDER_CHARACTERISTIC);
        assertThat(rejections.get(0).text).isEqualTo("Incoherent OrdType/TIF combination");
    }

    @Test
    void should_passGtcThrough_when_modernTif1() throws Exception {
        tradingStateCache.setState(1, TradingState.CONTINUOUS);
        // OrdType=2 (LIMIT), TIF=1 (GTC) — the SuppressWarnings-removal
        // commit means GTC reaches the matching command unchanged.
        Message nos = buildAuctionNos("M-008", "AAPL", 1, 2 /*LIMIT*/, 1 /*GTC*/, 100.0, 50.0);

        MatchingCommand cmd = Objects.requireNonNull(translator.translateNewOrder(
                nos, 1, 8L, 0, "CLIENT1", 0, null, rejectCallback()));

        assertThat(rejections).isEmpty();
        assertThat(cmd.timeInForce()).isEqualTo(1);
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private FIXTranslator.RejectionCallback rejectCallback() {
        return new FIXTranslator.RejectionCallback() {
            @Override
            public void rejectOrder(final Message original, final long orderId, final String reason) {
                rejections.add(new RejectRecord(0, reason));
            }
            @Override
            public void rejectOrderWithReason(final Message original, final long orderId,
                                               final int ordRejReason, final String reason) {
                rejections.add(new RejectRecord(ordRejReason, reason));
            }
            @Override
            public void rejectCancel(final Message original, final String reason) {
                rejections.add(new RejectRecord(0, reason));
            }
        };
    }

    private static Message buildAuctionNos(final String clOrdId, final String symbol, final int side,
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

    private record RejectRecord(int reason, String text) {}

    private static final class EchoCommandFactory
            implements FIXTranslator.MatchingCommandFactory {
        @Override
        public MatchingCommand newOrder(final int sessionId, final int instrumentId, final long orderId,
                final int side, final int orderType, final int accountId, final int firmId,
                final long price, final long stopPrice, final long qty, final long displayQty,
                final long minQty, final int timeInForce, final long receiptTimestampNs, final String clOrdId,
                final byte pegType, final int pegOffset, final long pegLimitPrice, final int execInstFlags) {
            return cmd(1, sessionId, instrumentId, orderId, side, orderType,
                    timeInForce, price, qty);
        }

        @Override
        public MatchingCommand cancel(final int sessionId, final int instrumentId, final long orderId) {
            return cmd(2, sessionId, instrumentId, orderId, 0, 0, 0, 0L, 0L);
        }

        @Override
        public MatchingCommand cancelReplace(final int sessionId, final int instrumentId, final long orderId,
                final int side, final int orderType, final int accountId, final int firmId,
                final long price, final long stopPrice, final long qty, final long displayQty,
                final long minQty, final int timeInForce, final long receiptTimestampNs, final String clOrdId,
                final byte pegType, final int pegOffset, final long pegLimitPrice, final int execInstFlags) {
            return cmd(3, sessionId, instrumentId, orderId, side, orderType,
                    timeInForce, price, qty);
        }

        private MatchingCommand cmd(final int type, final int sid, final int instrId, final long ordId,
                                     final int side, final int ot, final int tif, final long price, final long qty) {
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
                @Override public int timeInForce()          { return tif; }
                @Override public long receiptTimestampNs()  { return 0; }
                @Override public String clOrdId()           { return ""; }
            };
        }
    }
}
