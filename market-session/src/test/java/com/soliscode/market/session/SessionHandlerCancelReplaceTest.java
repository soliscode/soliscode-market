package com.soliscode.market.session;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Account;
import com.soliscode.market.api.Firm;
import com.soliscode.market.api.InMemoryInstrumentService;
import com.soliscode.market.api.InMemoryMembershipService;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.features.MarketFeatureSet;

import quickfix.Message;
import quickfix.SessionID;
import quickfix.field.ClOrdID;
import quickfix.field.MsgType;
import quickfix.field.OrdType;
import quickfix.field.OrderQty;
import quickfix.field.OrigClOrdID;
import quickfix.field.Price;
import quickfix.field.Side;
import quickfix.field.Symbol;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for `SessionHandler.onMessage` with MsgType=G (CancelReplace):
/// dispatches correctly, queue-full cleanup.
///
/// AC-FS-* FIX session ACs related to CancelReplace.
@Tag("unit")
class SessionHandlerCancelReplaceTest {

    private OrderContextStore orderContextStore;
    private RecordingTransport transport;
    private SessionHandler handler;

    @BeforeEach
    void setUp() {
        InMemoryInstrumentService instrumentService = new InMemoryInstrumentService();
        instrumentService.applyInstrumentCreated(
                new Instrument(1, "AAPL", 1, 0, 0, 1, 0, TradingMode.ORDER, 0, 0, false, null, 0, 0,
                        false, false, "DEFAULT", 0, 0),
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
                "SENDER", "TARGET", 0, SessionRegistry.SessionType.ORDER_ENTRY,
                Set.of(), true));
        sessionRegistry.bindSessionId(1, Objects.requireNonNull(sessionRegistry.get("SENDER", "TARGET")));

        MarketStateManager msm = new MarketStateManager();
        msm.open();
        SessionTradingStateCache tc = new SessionTradingStateCache();
        tc.setState(1, TradingState.CONTINUOUS);

        orderContextStore = new OrderContextStore();

        PreTradeValidator preTradeValidator = new PreTradeValidator(
                instrumentService, new LastTradePriceCache(16), new BestPriceCache(16),
                msm, tc, sessionRegistry,
                new KillSwitchRegistry(),
                membershipService,
                new RateLimitChecker(MessageWeightTable.allOnes(),
                        new FirmTokenBucketRegistry(), false, null, null, null),
                Long.MAX_VALUE, Long.MAX_VALUE, Integer.MAX_VALUE);

        FIXTranslator translator = new FIXTranslator(
                instrumentService, membershipService, sessionRegistry,
                orderContextStore, preTradeValidator,
                new StubMatchingCommandFactory());

        transport = new RecordingTransport(true);

        @SuppressWarnings("unchecked")
        Transport<MatchingCommand, MatchingEvent>[] shards = new Transport[]{transport};
        SessionDispatcher sessionDispatcher = new SessionDispatcher(shards, new int[]{0});

        SessionID fixSessionId = new SessionID("FIX.4.4", "SENDER", "TARGET");
        handler = SessionHandler.builder()
                .sessionId(1)
                .fixSessionId(fixSessionId)
                .translator(translator)
                .sessionDispatcher(sessionDispatcher)
                .orderContextStore(orderContextStore)
                .bestPriceCache(new BestPriceCache(16))
                .sessionTransport(transport)
                .featureSet(MarketFeatureSet.empty())
                // Trivial factory — this test does not exercise 35=q
                // MassCancelRequestType=7. Throwing is fine
                // because the test never invokes the mass-cancel path.
                .cancelAllCommandFactory(sid -> null)
                .build();
    }

    private void seedOrder(final long orderId, final String clOrdId, final String symbol, final long qty) {
        OrderContext immutable = new OrderContext(
                orderId, clOrdId, 1, 1,
                0, 0, 0, 10_000L, qty, 0L, 0L, 1, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        MutableOrderContext ctx = new MutableOrderContext(immutable, symbol, "ACCT1");
        orderContextStore.put(ctx);
    }

    private Message cancelReplaceMsg(final String origClOrdId, final String newClOrdId,
                                      final String symbol) throws Exception {
        Message msg = new Message();
        msg.getHeader().setString(MsgType.FIELD, "G");
        msg.setString(OrigClOrdID.FIELD, origClOrdId);
        msg.setString(ClOrdID.FIELD, newClOrdId);
        msg.setString(Symbol.FIELD, symbol);
        // Buy
        msg.setInt(Side.FIELD, 1);
        msg.setDouble(OrderQty.FIELD, 200.0);
        msg.setDecimal(Price.FIELD, new BigDecimal("1.5"));
        // Limit
        msg.setInt(OrdType.FIELD, 2);
        return msg;
    }

    // AC-FS-01: cancel/replace dispatched
    @Test
    void should_dispatchCancelReplace_when_validMessage() throws Exception {
        seedOrder(1L, "ORD-001", "AAPL", 100L);

        Message ocrr = cancelReplaceMsg("ORD-001", "ORD-002", "AAPL");
        handler.onMessage(ocrr, 0, "SENDER");

        assertThat(transport.sent).hasSize(1);
        // CancelReplace
        assertThat(transport.sent.get(0).commandType()).isEqualTo(3);
    }

    // AC-FS-02: pending replace flag set on dispatch
    @Test
    void should_setPendingReplace_when_dispatched() throws Exception {
        seedOrder(1L, "ORD-001", "AAPL", 100L);
        Message ocrr = cancelReplaceMsg("ORD-001", "ORD-002", "AAPL");
        handler.onMessage(ocrr, 0, "SENDER");

        MutableOrderContext ctx = Objects.requireNonNull(orderContextStore.get(1L));
        assertThat(ctx.isPendingReplace()).isTrue();
    }

    // AC-FS-03: queue full clears pending replace
    @Test
    void should_clearPendingReplace_when_queueFull() throws Exception {
        seedOrder(1L, "ORD-001", "AAPL", 100L);
        // simulate queue full
        transport.acceptSends = false;

        Message ocrr = cancelReplaceMsg("ORD-001", "ORD-002", "AAPL");
        handler.onMessage(ocrr, 0, "SENDER");

        MutableOrderContext ctx = Objects.requireNonNull(orderContextStore.get(1L));
        assertThat(ctx.isPendingReplace()).isFalse();
    }

    // AC-FS-04: rejection does not dispatch
    @Test
    void should_notDispatch_when_symbolMismatch() throws Exception {
        seedOrder(1L, "ORD-001", "AAPL", 100L);
        Message ocrr = cancelReplaceMsg("ORD-001", "ORD-002", "GOOG");
        handler.onMessage(ocrr, 0, "SENDER");

        assertThat(transport.sent).isEmpty();
    }

    // --- Stubs ---

    private static class RecordingTransport implements Transport<MatchingCommand, MatchingEvent> {
        private final List<MatchingCommand> sent = new ArrayList<>();
        private boolean acceptSends;

        RecordingTransport(final boolean acceptSendsArg) {
            this.acceptSends = acceptSendsArg;
        }

        @Override
        public boolean send(final MatchingCommand command) {
            if (acceptSends) {
                sent.add(command);
                return true;
            }
            return false;
        }

        @Override public @Nullable MatchingEvent poll() { return null; }
        @Override public int drain(final Consumer<MatchingEvent> handler, final int limit) { return 0; }
        @Override public void close() {}
    }

    private static final class StubMatchingCommandFactory implements FIXTranslator.MatchingCommandFactory {
        @Override
        public MatchingCommand newOrder(final int sessionId, final int instrumentId, final long orderId,
                                         final int side, final int orderType, final int accountId, final int firmId,
                                         final long price, final long stopPrice, final long qty, final long displayQty,
                                         final long minQty, final int timeInForce,
                                         final long receiptTimestampNs, final String clOrdId,
                                         final byte pegType, final int pegOffset, final long pegLimitPrice,
                                         final int execInstFlags) {
            return stubCommand(1, sessionId, instrumentId, orderId, qty);
        }

        @Override
        public MatchingCommand cancel(final int sessionId, final int instrumentId, final long orderId) {
            return stubCommand(2, sessionId, instrumentId, orderId, 0);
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
            return stubCommand(3, sessionId, instrumentId, orderId, qty);
        }

        private MatchingCommand stubCommand(final int cmdType, final int sessionId, final int instrumentId,
                                             final long orderId, final long qty) {
            return new MatchingCommand() {
                @Override public int commandType() { return cmdType; }
                @Override public int sessionId() { return sessionId; }
                @Override public int instrumentId() { return instrumentId; }
                @Override public long orderId() { return orderId; }
                @Override public int side() { return 0; }
                @Override public int orderType() { return 0; }
                @Override public int accountId() { return 0; }
                @Override public int firmId() { return 0; }
                @Override public long price() { return 0; }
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
