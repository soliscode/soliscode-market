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
import quickfix.field.MsgType;
import quickfix.field.OrdType;
import quickfix.field.OrderQty;
import quickfix.field.OrigClOrdID;
import quickfix.field.Price;
import quickfix.field.Side;
import quickfix.field.Symbol;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for `FIXTranslator.translateCancelReplace`: valid replacement, symbol mismatch,
/// terminal order, pending-replace.
///
/// AC-OL-*, AC-FS-* related to CancelReplace.
@Tag("unit")
class FIXTranslatorCancelReplaceTest {

    private InMemoryInstrumentService instrumentService;
    private InMemoryMembershipService membershipService;
    private SessionRegistry sessionRegistry;
    private OrderContextStore orderContextStore;
    private PreTradeValidator preTradeValidator;
    private StubMatchingCommandFactory commandFactory;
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

        commandFactory = new StubMatchingCommandFactory();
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

    private void seedOrder(final long orderId, final String clOrdId, final String symbol, final long qty) {
        OrderContext immutable = new OrderContext(
                orderId, clOrdId, 1, 1,
                0, 0, 0, 10_000L, qty, 0L, 0L, 1, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        MutableOrderContext ctx = new MutableOrderContext(immutable, symbol, "ACCT1");
        orderContextStore.put(ctx);
    }

    private Message cancelReplaceMsg(final String origClOrdId, final String newClOrdId, final String symbol,
                                      final double qty, final double price) throws Exception {
        Message msg = new Message();
        msg.getHeader().setString(MsgType.FIELD, "G");
        msg.setString(OrigClOrdID.FIELD, origClOrdId);
        msg.setString(ClOrdID.FIELD, newClOrdId);
        msg.setString(Symbol.FIELD, symbol);
        // Buy
        msg.setInt(Side.FIELD, 1);
        msg.setDouble(OrderQty.FIELD, qty);
        msg.setDecimal(Price.FIELD, new BigDecimal(price));
        // Limit
        msg.setInt(OrdType.FIELD, 2);
        return msg;
    }

    // AC-OL-01: valid cancel/replace
    @Test
    void should_translateValidCancelReplace() throws Exception {
        seedOrder(1L, "ORD-001", "AAPL", 100L);
        Message ocrr = cancelReplaceMsg("ORD-001", "ORD-002", "AAPL", 200.0, 1.5);

        MatchingCommand cmd = Objects.requireNonNull(translator.translateCancelReplace(
                ocrr, 1, 0, "SENDER", 0, null, rejectCallback()));

        assertThat(cmd).isNotNull();
        // CancelReplace
        assertThat(cmd.commandType()).isEqualTo(3);
        assertThat(cmd.orderId()).isEqualTo(1L);
        assertThat(cmd.quantity()).isEqualTo(200L);
        assertThat(rejections).isEmpty();
    }

    @Test
    void should_setPendingReplaceFlag_on_originalOrder() throws Exception {
        seedOrder(1L, "ORD-001", "AAPL", 100L);
        Message ocrr = cancelReplaceMsg("ORD-001", "ORD-002", "AAPL", 200.0, 1.5);

        translator.translateCancelReplace(ocrr, 1, 0, "SENDER", 0, null, rejectCallback());

        MutableOrderContext origCtx = Objects.requireNonNull(orderContextStore.get(1L));
        assertThat(origCtx.isPendingReplace()).isTrue();
    }

    @Test
    void should_updateClOrdIdIndex() throws Exception {
        seedOrder(1L, "ORD-001", "AAPL", 100L);
        Message ocrr = cancelReplaceMsg("ORD-001", "ORD-002", "AAPL", 200.0, 1.5);

        translator.translateCancelReplace(ocrr, 1, 0, "SENDER", 0, null, rejectCallback());

        assertThat(orderContextStore.lookupByClOrdId("ORD-002")).isEqualTo(1L);
    }

    // AC-OL-02: symbol mismatch rejection
    @Test
    void should_reject_when_symbolMismatch() throws Exception {
        seedOrder(1L, "ORD-001", "AAPL", 100L);
        Message ocrr = cancelReplaceMsg("ORD-001", "ORD-002", "GOOG", 200.0, 1.5);

        MatchingCommand cmd = translator.translateCancelReplace(
                ocrr, 1, 0, "SENDER", 0, null, rejectCallback());

        assertThat(cmd).isNull();
        assertThat(rejections).hasSize(1);
        assertThat(rejections.get(0)).contains("Symbol mismatch");
    }

    // AC-OL-03: terminal order rejection
    @Test
    void should_reject_when_orderAlreadyTerminal() throws Exception {
        seedOrder(1L, "ORD-001", "AAPL", 100L);
        // Simulate fully filled (leavesQty = 0)
        MutableOrderContext ctx = Objects.requireNonNull(orderContextStore.get(1L));
        ctx.addFill(100L, 10_000L);

        Message ocrr = cancelReplaceMsg("ORD-001", "ORD-002", "AAPL", 200.0, 1.5);

        MatchingCommand cmd = translator.translateCancelReplace(
                ocrr, 1, 0, "SENDER", 0, null, rejectCallback());

        assertThat(cmd).isNull();
        assertThat(rejections).hasSize(1);
        assertThat(rejections.get(0)).contains("terminal");
    }

    // AC-OL-04: pending replace rejection
    @Test
    void should_reject_when_orderPendingReplace() throws Exception {
        seedOrder(1L, "ORD-001", "AAPL", 100L);
        Objects.requireNonNull(orderContextStore.get(1L)).setPendingReplace(true);

        Message ocrr = cancelReplaceMsg("ORD-001", "ORD-002", "AAPL", 200.0, 1.5);

        MatchingCommand cmd = translator.translateCancelReplace(
                ocrr, 1, 0, "SENDER", 0, null, rejectCallback());

        assertThat(cmd).isNull();
        assertThat(rejections).hasSize(1);
        assertThat(rejections.get(0)).contains("pending replace");
    }

    // AC-OL-05: unknown OrigClOrdID
    @Test
    void should_reject_when_origClOrdIdUnknown() throws Exception {
        Message ocrr = cancelReplaceMsg("UNKNOWN", "ORD-002", "AAPL", 200.0, 1.5);

        MatchingCommand cmd = translator.translateCancelReplace(
                ocrr, 1, 0, "SENDER", 0, null, rejectCallback());

        assertThat(cmd).isNull();
        assertThat(rejections).hasSize(1);
        assertThat(rejections.get(0)).contains("Unknown OrigClOrdID");
    }

    // AC-OL-28: Side cannot change on cancel/replace
    @Test
    void should_reject_when_sideChanged() throws Exception {
        seedOrder(1L, "ORD-001", "AAPL", 100L);
        // seedOrder() always seeds side=0 (BUY); send a SELL replacement
        Message ocrr = cancelReplaceMsg("ORD-001", "ORD-002", "AAPL", 200.0, 1.5);
        // FIX Side=2 → SELL (domain side 1)
        ocrr.setInt(Side.FIELD, 2);

        MatchingCommand cmd = translator.translateCancelReplace(
                ocrr, 1, 0, "SENDER", 0, null, rejectCallback());

        assertThat(cmd).isNull();
        assertThat(rejections).hasSize(1);
        assertThat(rejections.get(0)).contains("Side cannot be changed");
    }

    // AC-OL-06: duplicate ClOrdID
    @Test
    void should_reject_when_newClOrdIdIsDuplicate() throws Exception {
        seedOrder(1L, "ORD-001", "AAPL", 100L);
        seedOrder(2L, "ORD-002", "AAPL", 100L);

        Message ocrr = cancelReplaceMsg("ORD-001", "ORD-002", "AAPL", 200.0, 1.5);

        MatchingCommand cmd = translator.translateCancelReplace(
                ocrr, 1, 0, "SENDER", 0, null, rejectCallback());

        assertThat(cmd).isNull();
        assertThat(rejections).hasSize(1);
        assertThat(rejections.get(0)).contains("Duplicate ClOrdID");
    }

    // --- Stub MatchingCommandFactory ---

    private static final class StubMatchingCommandFactory implements FIXTranslator.MatchingCommandFactory {
        @Override
        public MatchingCommand newOrder(final int sessionId, final int instrumentId, final long orderId,
                                         final int side, final int orderType, final int accountId, final int firmId,
                                         final long price, final long stopPrice, final long qty, final long displayQty,
                                         final long minQty, final int timeInForce,
                                         final long receiptTimestampNs, final String clOrdId,
                                         final byte pegType, final int pegOffset, final long pegLimitPrice,
                                         final int execInstFlags) {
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
                @Override public int sessionId() { return sessionId; }
                @Override public int instrumentId() { return instrumentId; }
                @Override public long orderId() { return orderId; }
                @Override public int side() { return side; }
                @Override public int orderType() { return orderType; }
                @Override public int accountId() { return 0; }
                @Override public int firmId() { return 0; }
                @Override public long price() { return price; }
                @Override public long stopPrice() { return 0; }
                @Override public long quantity() { return qty; }
                @Override public long displayQuantity() { return 0; }
                @Override public long minQuantity() { return 0; }
                @Override public long receiptTimestampNs() { return 0; }
                @Override public String clOrdId() { return ""; }
            };
        }
    }
}
