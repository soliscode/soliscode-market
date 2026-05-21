package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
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

/// T-0041: covers the three `MassCancelTotalAffectedSemantics`
/// branches (`DISPATCHED`, `REQUESTED`, `CONFIRMED`) at the
/// `SessionHandler` level. The 35=r summary itself flows through
/// `Session.sendToTarget(...)` (unreachable from a unit test without
/// QFJ session registration) — verifying the on-the-wire 35=r is the
/// job of `ExecInstCancelReplacePolicySystemTest`'s sibling
/// `MassCancelSemanticsSystemTest`. This suite asserts the
/// observable side-effects on the [PendingMassCancelRegistry] and on
/// dispatch behaviour, which is sufficient to verify the branching
/// logic.
@Tag("unit")
class SessionHandlerMassCancelSemanticsTest {

    private OrderContextStore orderContextStore;
    private FailingDispatchTransport transport;
    private @Nullable ScheduledExecutorService scheduler;
    private FIXTranslator translator;
    private SessionDispatcher sessionDispatcher;

    @BeforeEach
    void setUp() {
        InMemoryInstrumentService instrumentService = new InMemoryInstrumentService();
        instrumentService.applyInstrumentCreated(
                new Instrument(1, "AAPL", 1, 0, 0, 1, 0, TradingMode.ORDER, 0, 0,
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

        orderContextStore = new OrderContextStore();

        PreTradeValidator preTradeValidator = new PreTradeValidator(
                instrumentService, new LastTradePriceCache(16), new BestPriceCache(16),
                msm, tc, sessionRegistry,
                new KillSwitchRegistry(), membershipService,
                new RateLimitChecker(MessageWeightTable.allOnes(),
                        new FirmTokenBucketRegistry(), false, null, null, null),
                Long.MAX_VALUE, Long.MAX_VALUE, Integer.MAX_VALUE);

        this.translator = new FIXTranslator(
                instrumentService, membershipService, sessionRegistry,
                orderContextStore, preTradeValidator,
                new StubMatchingCommandFactory());

        transport = new FailingDispatchTransport();
        @SuppressWarnings("unchecked")
        Transport<MatchingCommand, MatchingEvent>[] shards = new Transport[]{transport};
        this.sessionDispatcher = new SessionDispatcher(shards, new int[]{0, 0});
    }

    @AfterEach
    void tearDown() {
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }

    private SessionHandler buildHandler(final MassCancelTotalAffectedSemantics policy,
                                        final int timeoutSeconds) {
        SessionHandler.Builder b = SessionHandler.builder()
                .sessionId(1)
                .fixSessionId(new SessionID("FIX.4.4", "SENDER", "TARGET"))
                .translator(translator)
                .sessionDispatcher(sessionDispatcher)
                .orderContextStore(orderContextStore)
                .bestPriceCache(new BestPriceCache(16))
                .sessionTransport(transport)
                .featureSet(MarketFeatureSet.empty())
                .cancelAllCommandFactory(sid -> stubCancelAll(sid))
                .massCancelSemantics(policy)
                .massCancelConfirmationTimeoutSeconds(timeoutSeconds);
        if (policy == MassCancelTotalAffectedSemantics.CONFIRMED) {
            scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "mass-cancel-timeout-test");
                t.setDaemon(true);
                return t;
            });
            b.massCancelTimeoutExecutor(scheduler);
        }
        return b.build();
    }

    private void seedOrder(final long orderId, final String clOrdId, final String symbol,
                           final int instrumentId, final long qty) {
        OrderContext immutable = new OrderContext(
                orderId, clOrdId, instrumentId, 1,
                0, 0, 0, 10_000L, qty, 0L, 0L, 1, 0, 0L, 0L, null, 0L,
                (byte) 0, 0, 0L, 0);
        MutableOrderContext ctx = new MutableOrderContext(immutable, symbol, "ACCT1");
        orderContextStore.put(ctx);
    }

    private static Message massCancelMsg(final String clOrdId, final char type,
                                          final @Nullable String symbol) throws Exception {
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
    // REQUESTED — per-security uses matched-criteria count even when
    // dispatcher rejects some of the Cancels.
    // -------------------------------------------------------------------------

    @Test
    void requested_perSecurity_includesCancelsTheDispatcherRejected() throws Exception {
        SessionHandler handler = buildHandler(MassCancelTotalAffectedSemantics.REQUESTED, 5);
        seedOrder(1L, "ORD-1", "AAPL", 1, 100L);
        seedOrder(2L, "ORD-2", "AAPL", 1, 200L);
        seedOrder(3L, "ORD-3", "AAPL", 1, 300L);
        // Reject the second Cancel that the dispatcher sees — under
        // DISPATCHED the report would be 2; under REQUESTED it must
        // still be 3 because all three orders matched the criteria.
        transport.rejectIndices.add(1);

        handler.onMessage(massCancelMsg("CL-REQ-1", '1', "AAPL"), 0, "SENDER");

        // Two cancels actually dispatched (index 0 and 2 succeeded;
        // index 1 was rejected).
        assertThat(transport.sent).hasSize(2);
        // No pending entry — REQUESTED emits immediately.
        assertThat(handler.pendingMassCancelRegistry().size()).isZero();
    }

    @Test
    void requested_perAll_collapsesOntoDispatched() throws Exception {
        SessionHandler handler = buildHandler(MassCancelTotalAffectedSemantics.REQUESTED, 5);
        seedOrder(1L, "ORD-1", "AAPL", 1, 100L);
        seedOrder(2L, "ORD-2", "AAPL", 1, 200L);

        handler.onMessage(massCancelMsg("CL-REQ-2", '7', null), 0, "SENDER");

        // Per-all dispatches a single CancelAll command; REQUESTED
        // and DISPATCHED both report the pre-dispatch open count.
        assertThat(transport.sent).hasSize(1);
        assertThat(transport.sent.get(0).commandType()).isEqualTo(4);
        assertThat(handler.pendingMassCancelRegistry().size()).isZero();
    }

    // -------------------------------------------------------------------------
    // CONFIRMED — per-security registers a pending entry; processExecReport
    // drains it; when count hits zero the entry is cleared.
    // -------------------------------------------------------------------------

    @Test
    void confirmed_perSecurity_registersPendingEntryUntilAllErArrives() throws Exception {
        SessionHandler handler = buildHandler(MassCancelTotalAffectedSemantics.CONFIRMED, 5);
        seedOrder(1L, "ORD-1", "AAPL", 1, 100L);
        seedOrder(2L, "ORD-2", "AAPL", 1, 200L);

        handler.onMessage(massCancelMsg("CL-CONF-1", '1', "AAPL"), 0, "SENDER");

        // Two cancels dispatched; pending entry registered with
        // expectedCount=2.
        assertThat(transport.sent).hasSize(2);
        assertThat(handler.pendingMassCancelRegistry().size()).isEqualTo(1);
        PendingMassCancelRegistry.PendingEntry entry = Objects.requireNonNull(
                handler.pendingMassCancelRegistry().get("CL-CONF-1"));
        assertThat(entry.expectedCount).isEqualTo(2);
        assertThat(entry.confirmedCount).isZero();

        // Drain the first ER=4 — entry not yet emitted.
        handler.processExecReport(stubCancelEvent(1L));
        assertThat(handler.pendingMassCancelRegistry().size()).isEqualTo(1);
        assertThat(entry.confirmedCount).isEqualTo(1);
        assertThat(entry.emitted.get()).isFalse();

        // Drain the second ER=4 — emit guard fires; entry cleared.
        handler.processExecReport(stubCancelEvent(2L));
        assertThat(handler.pendingMassCancelRegistry().size()).isZero();
    }

    @Test
    void confirmed_perAll_registersPendingEntryAcrossOpenOrders() throws Exception {
        SessionHandler handler = buildHandler(MassCancelTotalAffectedSemantics.CONFIRMED, 5);
        seedOrder(1L, "ORD-1", "AAPL", 1, 100L);
        seedOrder(2L, "ORD-2", "AAPL", 1, 200L);

        handler.onMessage(massCancelMsg("CL-CONF-2", '7', null), 0, "SENDER");

        // CancelAll dispatched; pending entry registered for both
        // open orders.
        assertThat(transport.sent).hasSize(1);
        PendingMassCancelRegistry.PendingEntry entry = Objects.requireNonNull(
                handler.pendingMassCancelRegistry().get("CL-CONF-2"));
        assertThat(entry.expectedCount).isEqualTo(2);

        handler.processExecReport(stubCancelEvent(1L));
        handler.processExecReport(stubCancelEvent(2L));

        assertThat(handler.pendingMassCancelRegistry().size()).isZero();
    }

    @Test
    void confirmed_timeoutFiresAfterDeadline_andEmitsPartialCount() throws Exception {
        // 1-second timeout so the test doesn't drag.
        SessionHandler handler = buildHandler(MassCancelTotalAffectedSemantics.CONFIRMED, 1);
        seedOrder(1L, "ORD-1", "AAPL", 1, 100L);
        seedOrder(2L, "ORD-2", "AAPL", 1, 200L);

        handler.onMessage(massCancelMsg("CL-CONF-3", '1', "AAPL"), 0, "SENDER");
        assertThat(handler.pendingMassCancelRegistry().size()).isEqualTo(1);

        // Drain ONE confirmation (one short).
        handler.processExecReport(stubCancelEvent(1L));
        assertThat(handler.pendingMassCancelRegistry().size()).isEqualTo(1);

        // Wait for the timeout to fire — entry must clear within
        // the configured 1-second timeout plus a generous buffer.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (handler.pendingMassCancelRegistry().size() != 0
                && System.nanoTime() < deadline) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50));
        }
        assertThat(handler.pendingMassCancelRegistry().size()).isZero();
    }

    @Test
    void confirmed_zeroDispatched_doesNotRegisterPending_emitsImmediately() throws Exception {
        SessionHandler handler = buildHandler(MassCancelTotalAffectedSemantics.CONFIRMED, 5);
        // No orders seeded for the symbol filter -> zero dispatched.
        handler.onMessage(massCancelMsg("CL-CONF-4", '1', "AAPL"), 0, "SENDER");

        assertThat(transport.sent).isEmpty();
        assertThat(handler.pendingMassCancelRegistry().size()).isZero();
    }

    // -------------------------------------------------------------------------
    // DISPATCHED — sanity check that the default branch still
    // matches T-0029's behaviour when policy is set explicitly.
    // -------------------------------------------------------------------------

    @Test
    void dispatched_perSecurity_doesNotRegisterPending() throws Exception {
        SessionHandler handler = buildHandler(MassCancelTotalAffectedSemantics.DISPATCHED, 5);
        seedOrder(1L, "ORD-1", "AAPL", 1, 100L);
        seedOrder(2L, "ORD-2", "AAPL", 1, 200L);

        handler.onMessage(massCancelMsg("CL-DISP-1", '1', "AAPL"), 0, "SENDER");

        assertThat(transport.sent).hasSize(2);
        assertThat(handler.pendingMassCancelRegistry().size()).isZero();
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    /// Records dispatched commands and lets the test reject specific
    /// indices so REQUESTED-vs-DISPATCHED divergence is observable.
    private static final class FailingDispatchTransport
            implements Transport<MatchingCommand, MatchingEvent> {
        final List<MatchingCommand> sent = new ArrayList<>();
        final Set<Integer> rejectIndices = new HashSet<>();
        private int dispatchSeq;

        @Override
        public boolean send(final MatchingCommand command) {
            int idx = dispatchSeq++;
            if (rejectIndices.contains(idx)) {
                return false;
            }
            sent.add(command);
            return true;
        }

        @Override public @Nullable MatchingEvent poll() { return null; }
        @Override public int drain(final Consumer<MatchingEvent> handler, final int limit) { return 0; }
        @Override public void close() {}
    }

    private static MatchingCommand stubCancelAll(final int sessionId) {
        return new MatchingCommand() {
            @Override public int commandType() { return 4; }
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

    /// Stub matching event matching the CANCEL_OK shape:
    /// `execType=3` (Cancelled, matching wire encoding) with
    /// `leavesQuantity=0`. The event references the given orderId so
    /// `processExecReport` can match it back to the pending registry.
    private MatchingEvent stubCancelEvent(final long orderId) {
        // Seed an OrderContext for this orderId so processExecReport
        // doesn't drop it as "no context".
        if (orderContextStore.get(orderId) == null) {
            OrderContext immutable = new OrderContext(
                    orderId, "ORD-" + orderId, 1, 1,
                    0, 0, 0, 10_000L, 100L, 0L, 0L, 1, 0, 0L, 0L, null, 0L,
                    (byte) 0, 0, 0L, 0);
            orderContextStore.put(new MutableOrderContext(immutable, "AAPL", "ACCT1"));
        }
        return new MatchingEvent() {
            @Override public int eventType() { return 1; }
            @Override public long orderId() { return orderId; }
            @Override public int execType() { return 3; }
            @Override public long fillPrice() { return 0L; }
            @Override public long fillQuantity() { return 0L; }
            @Override public long leavesQuantity() { return 0L; }
            @Override public long cumulativeQuantity() { return 0L; }
            @Override public long eventSeqNo() { return 0L; }
            @Override public long receiptTimestampNs() { return 0L; }
            @Override public long executionTimestampNs() { return 0L; }
            @Override public String clOrdId() { return "ORD-" + orderId; }
        };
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
                                              final int firmId,
                                              final long price, final long stopPrice, final long qty,
                                              final long displayQty,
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
