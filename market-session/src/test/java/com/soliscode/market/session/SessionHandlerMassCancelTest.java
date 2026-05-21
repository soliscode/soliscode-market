package com.soliscode.market.session;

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
import quickfix.field.MassCancelRequestType;
import quickfix.field.MsgType;
import quickfix.field.Symbol;

import static org.assertj.core.api.Assertions.assertThat;

/// Integration-style tests for `SessionHandler.handleMassCancel`
/// (T-0029 Phase B). Verifies the dispatch logic for the two
/// supported `MassCancelRequestType` scopes: per-security (`'1'`) and
/// cancel-all (`'7'`). Per-order ER=4 emission and 35=r summary
/// emission flow through QFJ `Session.sendToTarget(...)`, which is not
/// reachable in unit tests; this suite focuses on the observable
/// matching-command dispatch via [RecordingTransport].
@Tag("unit")
class SessionHandlerMassCancelTest {

    private OrderContextStore orderContextStore;
    private RecordingTransport transport;
    private SessionHandler handler;
    private RecordingCancelAllFactory cancelAllFactory;

    @BeforeEach
    void setUp() {
        InMemoryInstrumentService instrumentService = new InMemoryInstrumentService();
        instrumentService.applyInstrumentCreated(
                new Instrument(1, "AAPL", 1, 0, 0, 1, 0, TradingMode.ORDER, 0, 0,
                        false, null, 0, 0, false, false, "DEFAULT", 0, 0),
                Principal.SYSTEM);
        instrumentService.applyInstrumentCreated(
                new Instrument(2, "MSFT", 1, 0, 0, 1, 0, TradingMode.ORDER, 0, 0,
                        false, null, 0, 0, false, false, "DEFAULT", 0, 0),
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
        sessionRegistry.bindSessionId(1,
                Objects.requireNonNull(sessionRegistry.get("SENDER", "TARGET")));

        MarketStateManager msm = new MarketStateManager();
        msm.open();
        SessionTradingStateCache tc = new SessionTradingStateCache();
        tc.setState(1, TradingState.CONTINUOUS);
        tc.setState(2, TradingState.CONTINUOUS);

        orderContextStore = new OrderContextStore();

        PreTradeValidator preTradeValidator = new PreTradeValidator(
                instrumentService, new LastTradePriceCache(16), new BestPriceCache(16),
                msm, tc, sessionRegistry,
                new KillSwitchRegistry(), membershipService,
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
        SessionDispatcher sessionDispatcher = new SessionDispatcher(shards, new int[]{0, 0, 0});

        cancelAllFactory = new RecordingCancelAllFactory();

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
                .cancelAllCommandFactory(cancelAllFactory)
                .build();
    }

    private void seedOrder(final long orderId, final String clOrdId, final String symbol, final int instrumentId,
                           final long qty) {
        OrderContext immutable = new OrderContext(
                orderId, clOrdId, instrumentId, 1,
                0, 0, 0, 10_000L, qty, 0L, 0L, 1, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        MutableOrderContext ctx = new MutableOrderContext(immutable, symbol, "ACCT1");
        orderContextStore.put(ctx);
    }

    private static Message massCancelMsg(final String clOrdId, final char type, final @Nullable String symbol)
            throws Exception {
        Message msg = new Message();
        msg.getHeader().setField(new MsgType("q"));
        msg.setString(ClOrdID.FIELD, clOrdId);
        msg.setChar(MassCancelRequestType.FIELD, type);
        if (symbol != null) {
            msg.setString(Symbol.FIELD, symbol);
        }
        return msg;
    }

    // -------------------------------------------------------------------------
    // Per-security scope (MassCancelRequestType=1)
    // -------------------------------------------------------------------------

    @Test
    void perSecurityScope_dispatchesOneCancelPerMatchingOpenOrder() throws Exception {
        // Three open orders for session 1 across two instruments.
        seedOrder(1L, "ORD-1", "AAPL", 1, 100L);
        seedOrder(2L, "ORD-2", "AAPL", 1, 200L);
        seedOrder(3L, "ORD-3", "MSFT", 2, 50L);
        // Order from a different session — must NOT be cancelled.
        OrderContext immutable = new OrderContext(
                4L, "ORD-4", 1, /* sessionId= */ 99,
                0, 0, 0, 10_000L, 75L, 0L, 0L, 1, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        orderContextStore.put(new MutableOrderContext(immutable, "AAPL", "ACCT1"));

        handler.onMessage(massCancelMsg("CL-MASS-1", '1', "AAPL"), 0, "SENDER");

        // Only the AAPL orders for session 1 are cancelled — 2 commands.
        assertThat(transport.sent).hasSize(2);
        assertThat(transport.sent).allSatisfy(cmd -> {
            assertThat(cmd.commandType()).isEqualTo(2); // Cancel
            assertThat(cmd.sessionId()).isEqualTo(1);
            assertThat(cmd.instrumentId()).isEqualTo(1);
        });
        assertThat(transport.sent.stream().map(MatchingCommand::orderId).toList())
                .containsExactlyInAnyOrder(1L, 2L);
        assertThat(cancelAllFactory.invocations).isZero();
    }

    @Test
    void perSecurityScope_zeroMatchingOrders_dispatchesNoCancels() throws Exception {
        seedOrder(1L, "ORD-1", "MSFT", 2, 100L);
        handler.onMessage(massCancelMsg("CL-MASS-2", '1', "AAPL"), 0, "SENDER");
        assertThat(transport.sent).isEmpty();
    }

    @Test
    void perSecurityScope_onlyAffectsCallingSession() throws Exception {
        // Session 99 owns an AAPL order; session 1 owns an AAPL order.
        OrderContext other = new OrderContext(
                10L, "OTHER", 1, /* sessionId= */ 99,
                0, 0, 0, 10_000L, 50L, 0L, 0L, 1, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        orderContextStore.put(new MutableOrderContext(other, "AAPL", "ACCT1"));
        seedOrder(11L, "ORD-MINE", "AAPL", 1, 100L);

        handler.onMessage(massCancelMsg("CL-MASS-3", '1', "AAPL"), 0, "SENDER");

        assertThat(transport.sent).hasSize(1);
        assertThat(transport.sent.get(0).orderId()).isEqualTo(11L);
    }

    // -------------------------------------------------------------------------
    // Cancel-all scope (MassCancelRequestType=7)
    // -------------------------------------------------------------------------

    @Test
    void cancelAllScope_dispatchesOneCancelAllCommand() throws Exception {
        seedOrder(1L, "ORD-1", "AAPL", 1, 100L);
        seedOrder(2L, "ORD-2", "MSFT", 2, 50L);

        handler.onMessage(massCancelMsg("CL-MASS-4", '7', null), 0, "SENDER");

        // Cancel-all factory invoked once; the produced command was
        // dispatched once.
        assertThat(cancelAllFactory.invocations).isEqualTo(1);
        assertThat(cancelAllFactory.lastSessionId).isEqualTo(1);
        assertThat(transport.sent).hasSize(1);
        assertThat(transport.sent.get(0).commandType()).isEqualTo(4); // CANCEL_ALL
    }

    @Test
    void cancelAllScope_noOpenOrders_doesNotDispatchCancelAll() throws Exception {
        // No orders seeded.
        handler.onMessage(massCancelMsg("CL-MASS-5", '7', null), 0, "SENDER");
        // Per the handler: when countNonTerminal == 0, the 35=r ack
        // is emitted but no CancelAll is dispatched (saves a no-op
        // matching-layer round trip).
        assertThat(cancelAllFactory.invocations).isZero();
        assertThat(transport.sent).isEmpty();
    }

    // -------------------------------------------------------------------------
    // Reject paths
    // -------------------------------------------------------------------------

    @Test
    void unsupportedScope_dispatchesNoCommands() throws Exception {
        seedOrder(1L, "ORD-1", "AAPL", 1, 100L);
        handler.onMessage(massCancelMsg("CL-MASS-6", '5', "AAPL"), 0, "SENDER");
        assertThat(transport.sent).isEmpty();
        assertThat(cancelAllFactory.invocations).isZero();
    }

    @Test
    void unknownSymbol_onPerSecurityScope_dispatchesNoCancels() throws Exception {
        seedOrder(1L, "ORD-1", "AAPL", 1, 100L);
        handler.onMessage(massCancelMsg("CL-MASS-7", '1', "ZZZZ"), 0, "SENDER");
        assertThat(transport.sent).isEmpty();
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static final class RecordingTransport
            implements Transport<MatchingCommand, MatchingEvent> {
        final List<MatchingCommand> sent = new ArrayList<>();
        final boolean accept;

        RecordingTransport(final boolean acceptArg) { this.accept = acceptArg; }

        @Override
        public boolean send(final MatchingCommand command) {
            if (accept) {
                sent.add(command);
                return true;
            }
            return false;
        }

        @Override public @Nullable MatchingEvent poll() { return null; }
        @Override public int drain(final Consumer<MatchingEvent> handler, final int limit) { return 0; }
        @Override public void close() {}
    }

    private static final class RecordingCancelAllFactory
            implements CancelOnDisconnectHandler.CancelAllCommandFactory {
        int invocations;
        int lastSessionId;

        @Override
        public MatchingCommand buildCancelAll(final int sessionId) {
            invocations++;
            lastSessionId = sessionId;
            return stubCancelAll(sessionId);
        }

        private static MatchingCommand stubCancelAll(final int sessionId) {
            return new MatchingCommand() {
                @Override public int commandType() { return 4; } // CANCEL_ALL
                @Override public int sessionId() { return sessionId; }
                @Override public int instrumentId() { return -1; }
                @Override public long orderId() { return 0L; }
                @Override public int side() { return 0; }
                @Override public int orderType() { return 0; }
                @Override public int accountId() { return 0; }
                @Override public int firmId() { return 0; }
                @Override public long price() { return 0L; }
                @Override public long stopPrice() { return 0L; }
                @Override public long quantity() { return 0L; }
                @Override public long displayQuantity() { return 0L; }
                @Override public long minQuantity() { return 0L; }
                @Override public long receiptTimestampNs() { return 0L; }
                @Override public String clOrdId() { return ""; }
            };
        }
    }

    private static final class StubMatchingCommandFactory
            implements FIXTranslator.MatchingCommandFactory {
        @Override
        public MatchingCommand newOrder(final int sessionId, final int instrumentId, final long orderId,
                                         final int side, final int orderType, final int accountId, final int firmId,
                                         final long price, final long stopPrice, final long qty, final long displayQty,
                                         final long minQty, final int timeInForce, final long receiptTimestampNs,
                                         final String clOrdId, final byte pegType, final int pegOffset,
                                         final long pegLimitPrice, final int execInstFlags) {
            return stubCommand(1, sessionId, instrumentId, orderId, qty);
        }

        @Override
        public MatchingCommand cancel(final int sessionId, final int instrumentId, final long orderId) {
            return stubCommand(2, sessionId, instrumentId, orderId, 0L);
        }

        @Override
        public MatchingCommand cancelReplace(final int sessionId, final int instrumentId, final long orderId,
                                              final int side, final int orderType, final int accountId,
                                              final int firmId, final long price, final long stopPrice,
                                              final long qty, final long displayQty,
                                              final long minQty, final int timeInForce, final long receiptTimestampNs,
                                              final String clOrdId, final byte pegType, final int pegOffset,
                                              final long pegLimitPrice, final int execInstFlags) {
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
                @Override public long price() { return 0L; }
                @Override public long stopPrice() { return 0L; }
                @Override public long quantity() { return qty; }
                @Override public long displayQuantity() { return 0L; }
                @Override public long minQuantity() { return 0L; }
                @Override public long receiptTimestampNs() { return 0L; }
                @Override public String clOrdId() { return ""; }
            };
        }
    }
}
