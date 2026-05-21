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

import com.soliscode.market.api.InMemoryInstrumentService;
import com.soliscode.market.api.InMemoryMembershipService;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.InstrumentService;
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
import quickfix.field.MsgType;
import quickfix.field.Symbol;

import static org.assertj.core.api.Assertions.assertThat;

/// Integration-style tests for `SessionHandler.handleMassStatusRequest`
/// (T-0029 Phase C). Verifies the iteration filters and that the ER
/// stream calls `buildOrderStatus` once per non-terminal session order
/// matching any optional `Symbol` filter.
@Tag("unit")
class SessionHandlerMassStatusTest {

    private OrderContextStore orderContextStore;
    private RecordingExecutionReportBuilder execReportBuilder;
    private SessionHandler handler;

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

        execReportBuilder = new RecordingExecutionReportBuilder(
                new ExecIdGenerator(0), new DuplicateEventFilter(8),
                instrumentService, new LastTradePriceCache(16));

        @SuppressWarnings("unchecked")
        Transport<MatchingCommand, MatchingEvent>[] shards = new Transport[]{
                new NoopTransport()};
        SessionDispatcher sessionDispatcher = new SessionDispatcher(shards, new int[]{0, 0, 0});

        SessionID fixSessionId = new SessionID("FIX.4.4", "SENDER", "TARGET");
        handler = SessionHandler.builder()
                .sessionId(1)
                .fixSessionId(fixSessionId)
                .translator(translator)
                .sessionDispatcher(sessionDispatcher)
                .orderContextStore(orderContextStore)
                .execReportBuilder(execReportBuilder)
                .bestPriceCache(new BestPriceCache(16))
                .sessionTransport(new NoopTransport())
                .featureSet(MarketFeatureSet.empty())
                .cancelAllCommandFactory(sid -> null)
                .build();
    }

    private void seedOrder(final long orderId, final String clOrdId, final String symbol, final int instrumentId,
                           final int sessionId, final long qty) {
        OrderContext immutable = new OrderContext(
                orderId, clOrdId, instrumentId, sessionId,
                0, 0, 0, 10_000L, qty, 0L, 0L, 1, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        MutableOrderContext ctx = new MutableOrderContext(immutable, symbol, "ACCT1");
        orderContextStore.put(ctx);
    }

    private static Message massStatusMsg(final String massStatusReqId, final @Nullable String symbol)
            throws Exception {
        Message msg = new Message();
        msg.getHeader().setField(new MsgType("AF"));
        msg.setString(584, massStatusReqId);
        if (symbol != null) {
            msg.setString(Symbol.FIELD, symbol);
        }
        return msg;
    }

    @Test
    void noFilter_streamsOneStatusPerOpenOrderForCallingSession() throws Exception {
        seedOrder(1L, "ORD-1", "AAPL", 1, /* session */ 1, 100L);
        seedOrder(2L, "ORD-2", "MSFT", 2, 1, 50L);
        seedOrder(3L, "ORD-3", "AAPL", 1, /* other session */ 99, 200L);

        handler.onMessage(massStatusMsg("REQ-1", null), 0, "SENDER");

        assertThat(execReportBuilder.statusCalls).hasSize(2);
        assertThat(execReportBuilder.statusCalls.stream().map(c -> c.orderId).toList())
                .containsExactlyInAnyOrder(1L, 2L);
        assertThat(execReportBuilder.statusCalls.stream().map(c -> c.massStatusReqId).toList())
                .containsOnly("REQ-1");
    }

    @Test
    void symbolFilter_streamsOnlyMatchingSymbol() throws Exception {
        seedOrder(1L, "ORD-1", "AAPL", 1, 1, 100L);
        seedOrder(2L, "ORD-2", "MSFT", 2, 1, 50L);

        handler.onMessage(massStatusMsg("REQ-2", "AAPL"), 0, "SENDER");

        assertThat(execReportBuilder.statusCalls).hasSize(1);
        assertThat(execReportBuilder.statusCalls.get(0).orderId).isEqualTo(1L);
        assertThat(execReportBuilder.statusCalls.get(0).symbol).isEqualTo("AAPL");
    }

    @Test
    void filledOrderIsNotStreamed() throws Exception {
        seedOrder(1L, "ORD-1", "AAPL", 1, 1, 100L);
        // Mark the order as filled so leavesQty == 0.
        Objects.requireNonNull(orderContextStore.get(1L)).addFill(100L, 10_000L);
        seedOrder(2L, "ORD-2", "AAPL", 1, 1, 50L);

        handler.onMessage(massStatusMsg("REQ-3", null), 0, "SENDER");

        assertThat(execReportBuilder.statusCalls).hasSize(1);
        assertThat(execReportBuilder.statusCalls.get(0).orderId).isEqualTo(2L);
    }

    @Test
    void noOpenOrders_streamsZeroStatuses() throws Exception {
        handler.onMessage(massStatusMsg("REQ-4", null), 0, "SENDER");
        assertThat(execReportBuilder.statusCalls).isEmpty();
    }

    @Test
    void missingMassStatusReqId_skipsStreamWithNoStatuses() throws Exception {
        seedOrder(1L, "ORD-1", "AAPL", 1, 1, 100L);
        Message msg = new Message();
        msg.getHeader().setField(new MsgType("AF"));
        // No tag 584 — handler logs a warn and returns.
        handler.onMessage(msg, 0, "SENDER");
        assertThat(execReportBuilder.statusCalls).isEmpty();
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    /// Subclass of [ExecutionReportBuilder] that records each
    /// `buildOrderStatus` invocation. Production behaviour is preserved
    /// (the real builder is invoked) so the recorded outbound message
    /// is the actual FIX 35=8 ER snapshot — but tests focus on the
    /// recorded `(orderId, symbol, massStatusReqId)` triples.
    private static final class RecordingExecutionReportBuilder extends ExecutionReportBuilder {
        record StatusCall(long orderId, String symbol, String massStatusReqId) { }
        final List<StatusCall> statusCalls = new ArrayList<>();

        RecordingExecutionReportBuilder(final ExecIdGenerator gen, final DuplicateEventFilter filter,
                                         final InstrumentService inst,
                                         final LastTradePriceCache cache) {
            super(gen, filter, inst, cache);
        }

        @Override
        public Message buildOrderStatus(final MutableOrderContext ctx, final String massStatusReqId) {
            statusCalls.add(new StatusCall(ctx.orderId(), ctx.symbol(), massStatusReqId));
            return super.buildOrderStatus(ctx, massStatusReqId);
        }
    }

    private static final class NoopTransport
            implements Transport<MatchingCommand, MatchingEvent> {
        @Override public boolean send(final MatchingCommand command) { return true; }
        @Override public @Nullable MatchingEvent poll() { return null; }
        @Override public int drain(final Consumer<MatchingEvent> handler, final int limit) { return 0; }
        @Override public void close() {}
    }
}

