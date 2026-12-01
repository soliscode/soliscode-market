/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import org.agrona.ExpandableArrayBuffer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.Account;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.Firm;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.refdata.InMemoryMembershipService;
import com.soliscode.market.session.artiogen.builder.OrderCancelReplaceRequestEncoder;
import com.soliscode.market.session.artiogen.builder.OrderCancelRequestEncoder;
import com.soliscode.market.session.fixoe.MutableOeExecReportView;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0286 — a replace the matching engine confirms gives the session layer's order context the
/// replacement's quantity (and its other terms) and the engine's leaves, so the session layer's
/// own checks agree with matching: before, the context kept the order's original `OrderQty`, and
/// a replace that raised it left the context's leaves to reach 0 once fills passed the original
/// quantity, after which the session layer refused a cancel as "Order already terminal".
@Tag("unit")
class ReplaceUpdatesOrderContextTest {

    private static final long ORDER_ID = (1L << 48) | 7L;
    private static final byte[] TRANSACT_TIME = "20260101-00:00:00.000".getBytes(StandardCharsets.US_ASCII);

    @TempDir
    Path tempDir = Path.of(System.getProperty("java.io.tmpdir"));

    private OrderContextStore store = new OrderContextStore();
    private ArtioFixTranslator translator = newTranslator(store);
    private ArtioExecutionReportBuilder builder = newBuilder();
    private final List<String> rejections = new ArrayList<>();
    private long seqNo;

    @BeforeEach
    void setUp() {
        store = new OrderContextStore();
        translator = newTranslator(store);
        builder = newBuilder();
        rejections.clear();
        seqNo = 0;
    }

    @Test
    @DisplayName("replace up fills past the original quantity the cancel is forwarded")
    void replaceUpFillsPastTheOriginalQuantityTheCancelIsForwarded() {
        MutableOrderContext ctx = seed(100L);
        apply(ctx, ExecType.PARTIAL_FILL, 40, 60);
        apply(ctx, ExecType.PARTIAL_FILL, 40, 20);

        assertThat(replace("ORD-1", "RPL-1", 180L)).isNotNull();
        MutableOeExecReportView replaced = apply(ctx, ExecType.REPLACE, 0, 100);
        assertThat(replaced.orderQty()).as("the Replaced report's OrderQty").isEqualTo(180L);
        assertThat(ctx.quantity()).isEqualTo(180L);
        assertThat(ctx.leavesQty()).isEqualTo(100L);

        apply(ctx, ExecType.PARTIAL_FILL, 30, 70);
        assertThat(ctx.cumQty()).isEqualTo(110L);
        assertThat(ctx.leavesQty()).as("leaves after a fill past the original 100").isEqualTo(70L);
        assertThat(store.countNonTerminal(1, null)).as("still an open order").isEqualTo(1);

        assertThat(cancel("RPL-1", "CXL-1")).as("the cancel goes to matching").isNotNull();
        assertThat(rejections).isEmpty();
    }

    @Test
    @DisplayName("replace down fill to zero the order is terminal")
    void replaceDownFillToZeroTheOrderIsTerminal() {
        MutableOrderContext ctx = seed(100L);
        assertThat(replace("ORD-1", "RPL-1", 50L)).isNotNull();
        apply(ctx, ExecType.REPLACE, 0, 50);
        assertThat(ctx.quantity()).isEqualTo(50L);

        apply(ctx, ExecType.FILL, 50, 0);
        assertThat(ctx.leavesQty()).isZero();
        assertThat(store.countNonTerminal(1, null)).as("no longer open").isZero();

        assertThat(cancel("RPL-1", "CXL-1")).isNull();
        assertThat(rejections).containsExactly("CANCEL:Order already terminal");
    }

    @Test
    @DisplayName("a bust after a replace restores leaves up to the replaced quantity")
    void aBustAfterAReplaceRestoresLeavesUpToTheReplacedQuantity() {
        MutableOrderContext ctx = seed(100L);
        apply(ctx, ExecType.PARTIAL_FILL, 40, 60);
        assertThat(replace("ORD-1", "RPL-1", 180L)).isNotNull();
        apply(ctx, ExecType.REPLACE, 0, 140);
        apply(ctx, ExecType.PARTIAL_FILL, 50, 90);

        apply(ctx, ExecType.BUST_CANCEL, 50, 0);
        assertThat(ctx.cumQty()).isEqualTo(40L);
        assertThat(ctx.leavesQty()).as("not capped at the original 100").isEqualTo(140L);
    }

    @Test
    @DisplayName("a replace not yet confirmed changes neither quantity nor leaves")
    void aReplaceNotYetConfirmedChangesNeitherQuantityNorLeaves() {
        MutableOrderContext ctx = seed(100L);
        apply(ctx, ExecType.PARTIAL_FILL, 40, 60);
        assertThat(replace("ORD-1", "RPL-1", 180L)).isNotNull();

        assertThat(ctx.quantity()).isEqualTo(100L);
        assertThat(ctx.leavesQty()).isEqualTo(60L);
        // A fill of the order as it was, before the engine applies the replace.
        apply(ctx, ExecType.PARTIAL_FILL, 10, 50);
        assertThat(ctx.quantity()).isEqualTo(100L);
        assertThat(ctx.leavesQty()).isEqualTo(50L);
    }

    @Test
    @DisplayName("the start up rebuild takes leaves from the replace event")
    void theStartUpRebuildTakesLeavesFromTheReplaceEvent() {
        // No request: as at start-up, where the terms come from the context log.
        MutableOrderContext ctx = seed(100L);
        apply(ctx, ExecType.PARTIAL_FILL, 80, 20);
        apply(ctx, ExecType.REPLACE, 0, 100);
        assertThat(ctx.leavesQty()).isEqualTo(100L);
    }

    @Test
    @DisplayName("the context log carries the replaced terms across a restart")
    void theContextLogCarriesTheReplacedTermsAcrossARestart() {
        String dir = tempDir.resolve("ocl").toString();
        OrderContextLogWriter writer = new OrderContextLogWriter(dir);
        store.setLogWriter(writer);
        MutableOrderContext ctx = seed(100L);
        apply(ctx, ExecType.PARTIAL_FILL, 80, 20);
        assertThat(replace("ORD-1", "RPL-1", 180L)).isNotNull();
        apply(ctx, ExecType.REPLACE, 0, 100);
        store.replaced(ctx);
        writer.close();

        OrderContextStore restarted = new OrderContextStore();
        OrderContextLogWriter reopened = new OrderContextLogWriter(dir);
        try {
            reopened.replayInto(restarted);
        } finally {
            reopened.close();
        }
        MutableOrderContext recovered = Objects.requireNonNull(restarted.get(ORDER_ID));
        assertThat(recovered.quantity()).isEqualTo(180L);
        assertThat(recovered.clOrdId()).isEqualTo("RPL-1");
        // The rebuild then applies the order's events: its fills, then the replace.
        ArtioExecutionReportBuilder rebuild = newBuilder();
        rebuild.build(event(ExecType.PARTIAL_FILL, 80, 20), recovered, 0);
        rebuild.build(event(ExecType.REPLACE, 0, 100), recovered, 0);
        rebuild.build(event(ExecType.PARTIAL_FILL, 30, 70), recovered, 0);
        assertThat(recovered.leavesQty()).isEqualTo(70L);
    }

    @Test
    @DisplayName("the spare takes the replaced terms and keeps its fill state")
    void theSpareTakesTheReplacedTermsAndKeepsItsFillState() {
        MutableOrderContext ctx = seed(100L);
        apply(ctx, ExecType.PARTIAL_FILL, 80, 20);
        assertThat(replace("ORD-1", "RPL-1", 180L)).isNotNull();
        apply(ctx, ExecType.REPLACE, 0, 100);

        // The spare's copy, with the fills it applied itself.
        OrderContextStore spare = new OrderContextStore();
        ExpandableArrayBuffer buffer = new ExpandableArrayBuffer(OrderContextCodec.MAX_LENGTH);
        int length = OrderContextCodec.encode(seedContext(100L), buffer, 0);
        spare.putReplica(OrderContextCodec.decode(buffer, 0));
        MutableOrderContext copy = Objects.requireNonNull(spare.get(ORDER_ID));
        copy.addFill(80, 10_000L);

        OrderContextCodec.encode(ctx, buffer, 0);
        spare.replacedReplica(OrderContextCodec.decode(buffer, 0));
        assertThat(length).isPositive();
        assertThat(copy.quantity()).isEqualTo(180L);
        assertThat(copy.cumQty()).isEqualTo(80L);
        assertThat(copy.leavesQty()).isEqualTo(100L);
    }

    // --- helpers ---

    private MutableOrderContext seed(final long qty) {
        MutableOrderContext ctx = seedContext(qty);
        store.put(ctx);
        return ctx;
    }

    private static MutableOrderContext seedContext(final long qty) {
        OrderContext immutable = new OrderContext(
                ORDER_ID, "ORD-1", 1, 1,
                0, 0, 0, 10_000L, qty, 0L, 0L, 1, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        return new MutableOrderContext(immutable, "AAPL", "ACCT1");
    }

    private MutableOeExecReportView apply(final MutableOrderContext ctx, final ExecType execType,
                                          final long fillQty, final long leaves) {
        MutableOeExecReportView view = new MutableOeExecReportView();
        builder.fill(event(execType, fillQty, leaves), ctx, 0, view);
        return view;
    }

    private MatchingEvent event(final ExecType execType, final long fillQty, final long leaves) {
        final long seq = ++seqNo;
        return new MatchingEvent() {
            @Override public int eventType() { return 1; }
            @Override public long orderId() { return ORDER_ID; }
            @Override public int execType() { return execType.wireValue(); }
            @Override public long fillPrice() { return fillQty > 0 ? 10_000L : 0L; }
            @Override public long fillQuantity() { return fillQty; }
            @Override public long leavesQuantity() { return leaves; }
            @Override public long cumulativeQuantity() { return 0L; }
            @Override public long eventSeqNo() { return seq; }
            @Override public long receiptTimestampNs() { return 0L; }
            @Override public long executionTimestampNs() { return 0L; }
            @Override public long fillId() { return fillQty > 0 ? seq : 0L; }
            @Override public String clOrdId() { return "ORD-1"; }
        };
    }

    private @Nullable MatchingCommand replace(final String origClOrdId, final String clOrdId, final long qty) {
        OrderCancelReplaceRequestEncoder enc = new OrderCancelReplaceRequestEncoder();
        enc.origClOrdID(origClOrdId);
        enc.clOrdID(clOrdId);
        enc.handlInst('1');
        enc.instrument().symbol("AAPL");
        enc.side('1');
        enc.orderQtyData().orderQty(qty, 0);
        enc.price(1, 0);
        enc.ordType('2');
        enc.transactTime(TRANSACT_TIME);
        ArtioOutboundTestSupport.EncodedFrame f = ArtioOutboundTestSupport.encode(enc);
        return translator.translateCancelReplace(f.buffer(), f.offset(), f.length(),
                1, 0, "SENDER", 0, null, rejectCallback());
    }

    private @Nullable MatchingCommand cancel(final String origClOrdId, final String clOrdId) {
        OrderCancelRequestEncoder enc = new OrderCancelRequestEncoder();
        enc.clOrdID(clOrdId);
        enc.origClOrdID(origClOrdId);
        enc.instrument().symbol("AAPL");
        enc.side('1');
        enc.transactTime(TRANSACT_TIME);
        ArtioOutboundTestSupport.EncodedFrame f = ArtioOutboundTestSupport.encode(enc);
        return translator.translateCancel(f.buffer(), f.offset(), f.length(), 1, "SENDER", null, rejectCallback());
    }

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

    private static ArtioExecutionReportBuilder newBuilder() {
        InMemoryInstrumentService instruments = instruments();
        return new ArtioExecutionReportBuilder(new ExecIdGenerator(0), new DuplicateEventFilter(2),
                instruments, new LastTradePriceCache(16));
    }

    private static InMemoryInstrumentService instruments() {
        InMemoryInstrumentService instruments = new InMemoryInstrumentService();
        instruments.applyInstrumentCreated(
                new Instrument(1, "AAPL", 1, 0, 0, 1, 0, TradingMode.ORDER,
                        0, 0, false, null, 0, 0, false, false, "DEFAULT", 0, 0),
                Principal.SYSTEM);
        return instruments;
    }

    private static ArtioFixTranslator newTranslator(final OrderContextStore contexts) {
        InMemoryInstrumentService instruments = instruments();
        InMemoryMembershipService membership = new InMemoryMembershipService();
        membership.applyFirmCreated(new Firm(1, "firm1", false, false, 0L, 0L), Principal.SYSTEM);
        membership.applyAccountCreated(new Account(1, 1, "ACCT1", false, 0, 0, 0, 0, 0, 0, 0, 0L, 0L),
                Principal.SYSTEM);
        SessionRegistry sessions = new SessionRegistry();
        sessions.register(new SessionRegistry.SessionInfo(
                "SENDER", "TARGET", 0, SessionRegistry.SessionType.ORDER_ENTRY, Set.of(), true));
        sessions.bindSessionId(1, Objects.requireNonNull(sessions.get("SENDER", "TARGET")));
        MarketStateManager market = new MarketStateManager();
        market.open();
        SessionTradingStateCache tradingStates = new SessionTradingStateCache();
        tradingStates.setState(1, TradingState.CONTINUOUS);
        PreTradeValidator validator = new PreTradeValidator(
                instruments, new LastTradePriceCache(16), new BestPriceCache(16),
                market, tradingStates, sessions, new KillSwitchRegistry(), membership,
                new RateLimitChecker(MessageWeightTable.allOnes(), RateLimitSettings.withDefaults(true)),
                Long.MAX_VALUE, Long.MAX_VALUE, Integer.MAX_VALUE);
        return new ArtioFixTranslator(instruments, membership, sessions, contexts, validator,
                new StubMatchingCommandFactory());
    }

    private static final class StubMatchingCommandFactory
            implements ArtioFixTranslator.MatchingCommandFactory {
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
