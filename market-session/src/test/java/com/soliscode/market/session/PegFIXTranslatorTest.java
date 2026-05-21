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
import com.soliscode.market.api.NonContPhaseAction;
import com.soliscode.market.api.OffsetMode;
import com.soliscode.market.api.PegConfig;
import com.soliscode.market.api.PegType;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.UnavailableRefAction;

import quickfix.Message;
import quickfix.field.ClOrdID;
import quickfix.field.MsgType;
import quickfix.field.OrdType;
import quickfix.field.OrderQty;
import quickfix.field.Price;
import quickfix.field.Side;
import quickfix.field.Symbol;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for Feature 025 (Peg Orders) — FIXTranslator.translateNewOrder peg-field parsing.
///
/// Verifies that FIX tags 1094 (PegPriceType), 211 (PegOffsetValue), and 1096 (PegLimitPrice)
/// are correctly mapped to domain PegType wire values, pegOffset, and pegLimitPrice fields
/// in the resulting MatchingCommand and OrderContext.
@Tag("unit")
class PegFIXTranslatorTest {

    private InMemoryInstrumentService instrumentService;
    private InMemoryMembershipService membershipService;
    private SessionRegistry sessionRegistry;
    private OrderContextStore orderContextStore;
    private PreTradeValidator preTradeValidator;
    private CapturingMatchingCommandFactory commandFactory;
    private FIXTranslator translator;
    private List<String> rejections;

    @BeforeEach
    void setUp() {
        instrumentService = new InMemoryInstrumentService();
        instrumentService.applyInstrumentCreated(
                new Instrument(1, "AAPL", 1, 0, 0, 1, 0, TradingMode.ORDER,
                        0, 0, false, null, 0, 0, false, false, "DEFAULT", 0, 0),
                Principal.SYSTEM);

        membershipService = new InMemoryMembershipService();
        membershipService.applyFirmCreated(
                new Firm(1, "firm1", false, false, 0L, 0L),
                Principal.SYSTEM);
        membershipService.applyAccountCreated(
                new Account(1, 1, "ACCT1", false,
                        0, 0, 0, 0, 0, 0, 0, 0L, 0L),
                Principal.SYSTEM);

        sessionRegistry = new SessionRegistry();
        sessionRegistry.register(new SessionRegistry.SessionInfo(
                "SENDER", "TARGET", 0, SessionRegistry.SessionType.ORDER_ENTRY,
                Set.of(), true));
        sessionRegistry.bindSessionId(1, Objects.requireNonNull(sessionRegistry.get("SENDER", "TARGET")));

        orderContextStore = new OrderContextStore();

        MarketStateManager msm = new MarketStateManager();
        msm.open();
        SessionTradingStateCache tc = new SessionTradingStateCache();
        tc.setState(1, TradingState.CONTINUOUS);

        preTradeValidator = new PreTradeValidator(
                instrumentService, new LastTradePriceCache(16), new BestPriceCache(16),
                msm, tc, sessionRegistry,
                new KillSwitchRegistry(),
                membershipService,
                new RateLimitChecker(MessageWeightTable.allOnes(),
                        new FirmTokenBucketRegistry(), false, null, null, null),
                Long.MAX_VALUE, Long.MAX_VALUE, Integer.MAX_VALUE);

        // Enable all peg types so validator does not reject peg orders under test
        Set<Byte> allPegTypes = Set.of(
                PegType.BID_PEG.wireValue(),
                PegType.ASK_PEG.wireValue(),
                PegType.MID_PEG.wireValue(),
                PegType.MARKET_PEG.wireValue(),
                PegType.LAST_PEG.wireValue());
        preTradeValidator.setPegConfig(new PegConfig(
                true, allPegTypes, OffsetMode.ANY_OFFSET,
                UnavailableRefAction.ACCEPT_AND_HOLD,
                NonContPhaseAction.HOLD_DORMANT, 8));

        commandFactory = new CapturingMatchingCommandFactory();
        translator = new FIXTranslator(
                instrumentService, membershipService, sessionRegistry,
                orderContextStore, preTradeValidator, commandFactory);

        rejections = new ArrayList<>();
    }

    private FIXTranslator.RejectionCallback rejectCallback() {
        return new FIXTranslator.RejectionCallback() {
            @Override
            public void rejectOrder(final Message original, final long orderId, final String reason) {
                rejections.add("ORDER:" + reason);
            }
            @Override
            public void rejectCancel(final Message original, final String reason) {
                rejections.add("CANCEL:" + reason);
            }
        };
    }

    private Message nosMsg(final String clOrdId, final int fixSide) throws Exception {
        Message msg = new Message();
        msg.getHeader().setString(MsgType.FIELD, "D");
        msg.setString(ClOrdID.FIELD, clOrdId);
        msg.setString(Symbol.FIELD, "AAPL");
        msg.setInt(Side.FIELD, fixSide);
        msg.setInt(OrdType.FIELD, 2);   // Limit
        msg.setDouble(OrderQty.FIELD, 100.0);
        msg.setDecimal(Price.FIELD, new BigDecimal("1.50"));
        return msg;
    }

    // --- PegPriceType (tag 1094) mapping ---

    // Tag 1094=5 + buy side (FIX Side=1) → BID_PEG
    @Test
    void should_mapPegPriceType5_buySide_to_BID_PEG() throws Exception {
        Message nos = nosMsg("ORD-001", 1);
        nos.setString(1094, "5");

        MatchingCommand cmd = translator.translateNewOrder(
                nos, 1, 1L, 1, "SENDER", 0, null, rejectCallback());

        assertThat(cmd).isNotNull();
        assertThat(rejections).isEmpty();

        MutableOrderContext ctx = Objects.requireNonNull(orderContextStore.get(1L));
        assertThat(ctx.pegType()).isEqualTo(PegType.BID_PEG.wireValue());
    }

    // Tag 1094=5 + sell side (FIX Side=2) → ASK_PEG
    @Test
    void should_mapPegPriceType5_sellSide_to_ASK_PEG() throws Exception {
        Message nos = nosMsg("ORD-002", 2);
        nos.setString(1094, "5");

        MatchingCommand cmd = translator.translateNewOrder(
                nos, 1, 2L, 1, "SENDER", 0, null, rejectCallback());

        assertThat(cmd).isNotNull();
        assertThat(rejections).isEmpty();

        MutableOrderContext ctx = Objects.requireNonNull(orderContextStore.get(2L));
        assertThat(ctx.pegType()).isEqualTo(PegType.ASK_PEG.wireValue());
    }

    // Tag 1094=2 → MID_PEG (buy side)
    @Test
    void should_mapPegPriceType2_buySide_to_MID_PEG() throws Exception {
        Message nos = nosMsg("ORD-003", 1);
        nos.setString(1094, "2");

        MatchingCommand cmd = translator.translateNewOrder(
                nos, 1, 3L, 1, "SENDER", 0, null, rejectCallback());

        assertThat(cmd).isNotNull();
        MutableOrderContext ctx = Objects.requireNonNull(orderContextStore.get(3L));
        assertThat(ctx.pegType()).isEqualTo(PegType.MID_PEG.wireValue());
    }

    // Tag 1094=2 → MID_PEG (sell side)
    @Test
    void should_mapPegPriceType2_sellSide_to_MID_PEG() throws Exception {
        Message nos = nosMsg("ORD-004", 2);
        nos.setString(1094, "2");

        MatchingCommand cmd = translator.translateNewOrder(
                nos, 1, 4L, 1, "SENDER", 0, null, rejectCallback());

        assertThat(cmd).isNotNull();
        MutableOrderContext ctx = Objects.requireNonNull(orderContextStore.get(4L));
        assertThat(ctx.pegType()).isEqualTo(PegType.MID_PEG.wireValue());
    }

    // Tag 1094=4 + buy side → MARKET_PEG
    @Test
    void should_mapPegPriceType4_to_MARKET_PEG() throws Exception {
        Message nos = nosMsg("ORD-005", 1);
        nos.setString(1094, "4");

        MatchingCommand cmd = translator.translateNewOrder(
                nos, 1, 5L, 1, "SENDER", 0, null, rejectCallback());

        assertThat(cmd).isNotNull();
        MutableOrderContext ctx = Objects.requireNonNull(orderContextStore.get(5L));
        assertThat(ctx.pegType()).isEqualTo(PegType.MARKET_PEG.wireValue());
    }

    /// T-0065 — Tag 1094=3 → LAST_PEG (regardless of side; the reference
    /// price is the last trade, not a side-specific BBO).
    @Test
    void should_mapPegPriceType3_to_LAST_PEG_buy() throws Exception {
        Message nos = nosMsg("ORD-LAST-B", 1);
        nos.setString(1094, "3");

        MatchingCommand cmd = translator.translateNewOrder(
                nos, 1, 50L, 1, "SENDER", 0, null, rejectCallback());

        assertThat(cmd).isNotNull();
        assertThat(rejections).isEmpty();
        MutableOrderContext ctx = Objects.requireNonNull(orderContextStore.get(50L));
        assertThat(ctx.pegType()).isEqualTo(PegType.LAST_PEG.wireValue());
    }

    @Test
    void should_mapPegPriceType3_to_LAST_PEG_sell() throws Exception {
        Message nos = nosMsg("ORD-LAST-S", 2);
        nos.setString(1094, "3");

        MatchingCommand cmd = translator.translateNewOrder(
                nos, 1, 51L, 1, "SENDER", 0, null, rejectCallback());

        assertThat(cmd).isNotNull();
        MutableOrderContext ctx = Objects.requireNonNull(orderContextStore.get(51L));
        assertThat(ctx.pegType()).isEqualTo(PegType.LAST_PEG.wireValue());
    }

    // Tag 1094 with an invalid value (99) → NONE
    @Test
    void should_mapPegPriceTypeInvalid_to_NONE() throws Exception {
        Message nos = nosMsg("ORD-006", 1);
        nos.setString(1094, "99");

        MatchingCommand cmd = translator.translateNewOrder(
                nos, 1, 6L, 1, "SENDER", 0, null, rejectCallback());

        assertThat(cmd).isNotNull();
        assertThat(rejections).isEmpty();
        MutableOrderContext ctx = Objects.requireNonNull(orderContextStore.get(6L));
        assertThat(ctx.pegType()).isEqualTo(PegType.NONE.wireValue());
    }

    // --- PegOffsetValue (tag 211) ---

    // Tag 211 = -1 → pegOffset set to -1
    @Test
    void should_parsePegOffset_negativeValue() throws Exception {
        Message nos = nosMsg("ORD-007", 1);
        nos.setString(1094, "5");
        nos.setDouble(211, -1.0);

        MatchingCommand cmd = translator.translateNewOrder(
                nos, 1, 7L, 1, "SENDER", 0, null, rejectCallback());

        assertThat(cmd).isNotNull();
        MutableOrderContext ctx = Objects.requireNonNull(orderContextStore.get(7L));
        assertThat(ctx.pegOffset()).isEqualTo(-1);
    }

    // Tag 211 = +2 → pegOffset set to 2
    @Test
    void should_parsePegOffset_positiveValue() throws Exception {
        Message nos = nosMsg("ORD-008", 1);
        nos.setString(1094, "5");
        nos.setDouble(211, 2.0);

        MatchingCommand cmd = translator.translateNewOrder(
                nos, 1, 8L, 1, "SENDER", 0, null, rejectCallback());

        assertThat(cmd).isNotNull();
        MutableOrderContext ctx = Objects.requireNonNull(orderContextStore.get(8L));
        assertThat(ctx.pegOffset()).isEqualTo(2);
    }

    // --- PegLimitPrice (tag 1096) ---

    // Tag 1096 present → pegLimitPrice set to fixed-point value
    @Test
    void should_parsePegLimitPrice_when_tag1096Present() throws Exception {
        Message nos = nosMsg("ORD-009", 1);
        nos.setString(1094, "5");
        nos.setDecimal(1096, new BigDecimal("1.50"));

        MatchingCommand cmd = translator.translateNewOrder(
                nos, 1, 9L, 1, "SENDER", 0, null, rejectCallback());

        assertThat(cmd).isNotNull();
        MutableOrderContext ctx = Objects.requireNonNull(orderContextStore.get(9L));
        // 1.50 * 10,000 = 15,000
        assertThat(ctx.pegLimitPrice()).isEqualTo(15_000L);
    }

    // --- All peg tags absent → NONE, 0, 0 ---

    @Test
    void should_defaultToNone_when_noPegTagsPresent() throws Exception {
        Message nos = nosMsg("ORD-010", 1);
        // No tag 1094, 211, or 1096

        MatchingCommand cmd = translator.translateNewOrder(
                nos, 1, 10L, 1, "SENDER", 0, null, rejectCallback());

        assertThat(cmd).isNotNull();
        assertThat(rejections).isEmpty();
        MutableOrderContext ctx = Objects.requireNonNull(orderContextStore.get(10L));
        assertThat(ctx.pegType()).isEqualTo(PegType.NONE.wireValue());
        assertThat(ctx.pegOffset()).isEqualTo(0);
        assertThat(ctx.pegLimitPrice()).isEqualTo(0L);
    }

    // --- MatchingCommand carries the peg fields ---

    @Test
    void should_propagatePegFields_to_MatchingCommand() throws Exception {
        Message nos = nosMsg("ORD-011", 1);
        nos.setString(1094, "5");   // BID_PEG on buy
        nos.setDouble(211, -1.0);
        nos.setDecimal(1096, new BigDecimal("1.25"));

        translator.translateNewOrder(nos, 1, 11L, 1, "SENDER", 0, null, rejectCallback());

        assertThat(commandFactory.lastPegType).isEqualTo(PegType.BID_PEG.wireValue());
        assertThat(commandFactory.lastPegOffset).isEqualTo(-1);
        assertThat(commandFactory.lastPegLimitPrice).isEqualTo(12_500L);
    }

    // --- Stub / capturing MatchingCommandFactory ---

    private static final class CapturingMatchingCommandFactory implements FIXTranslator.MatchingCommandFactory {

        byte lastPegType;
        int lastPegOffset;
        long lastPegLimitPrice;

        @Override
        public MatchingCommand newOrder(final int sessionId, final int instrumentId, final long orderId,
                                        final int side, final int orderType, final int accountId, final int firmId,
                                        final long price, final long stopPrice, final long qty, final long displayQty,
                                        final long minQty, final int timeInForce,
                                        final long receiptTimestampNs, final String clOrdId,
                                        final byte pegType, final int pegOffset, final long pegLimitPrice,
                                        final int execInstFlags) {
            lastPegType = pegType;
            lastPegOffset = pegOffset;
            lastPegLimitPrice = pegLimitPrice;
            return stubCommand(1, sessionId, instrumentId, orderId, side, orderType, price, qty);
        }

        @Override
        public MatchingCommand cancel(final int sessionId, final int instrumentId, final long orderId) {
            return stubCommand(2, sessionId, instrumentId, orderId, 0, 0, 0, 0);
        }

        @Override
        public MatchingCommand cancelReplace(final int sessionId, final int instrumentId, final long orderId,
                                              final int side, final int orderType, final int accountId,
                                              final int firmId,
                                              final long price, final long stopPrice, final long qty,
                                              final long displayQty,
                                              final long minQty, final int timeInForce,
                                              final long receiptTimestampNs, final String clOrdId,
                                              final byte pegType, final int pegOffset, final long pegLimitPrice,
                                              final int execInstFlags) {
            return stubCommand(3, sessionId, instrumentId, orderId, side, orderType, price, qty);
        }

        private MatchingCommand stubCommand(final int cmdType, final int sessionId, final int instrumentId,
                                             final long orderId, final int side, final int orderType,
                                             final long price, final long qty) {
            return new MatchingCommand() {
                @Override public int commandType() { return cmdType; }
                @Override public int sessionId()   { return sessionId; }
                @Override public int instrumentId() { return instrumentId; }
                @Override public long orderId()    { return orderId; }
                @Override public int side()        { return side; }
                @Override public int orderType()   { return orderType; }
                @Override public int accountId()   { return 0; }
                @Override public int firmId()      { return 0; }
                @Override public long price()      { return price; }
                @Override public long stopPrice()  { return 0; }
                @Override public long quantity()   { return qty; }
                @Override public long displayQuantity() { return 0; }
                @Override public long minQuantity() { return 0; }
                @Override public long receiptTimestampNs() { return 0; }
                @Override public String clOrdId()  { return ""; }
            };
        }
    }
}
