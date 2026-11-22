/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.EntryPolicy;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.PostCloseMode;
import com.soliscode.market.api.RefusalReason;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;

/// F-035 / TT-6 — `InstrumentProcessor` freeze-gate behaviour. Drives the
/// state store directly to control the freeze window relative to
/// `System.nanoTime()` (rather than mocking a Clock).
@Tag("unit")
class InstrumentProcessorAuctionFreezeTest {

    private static final int INSTRUMENT_ID = 1;
    private static final long ONE_MILLI_NANOS = 1_000_000L;
    /// 5ms freeze window used throughout this class.
    private static final long FREEZE_WINDOW_NANOS = 5 * ONE_MILLI_NANOS;
    /// Far-future deadline: ensures freeze window is NOT in effect.
    private static final long FAR_FUTURE_DELTA_NANOS = 60_000L * ONE_MILLI_NANOS;

    @Test
    @DisplayName("should accept new order when outside freeze window")
    void shouldAcceptNewOrderWhenOutsideFreezeWindow() {
        Fixture f = new Fixture(FREEZE_WINDOW_NANOS, FREEZE_WINDOW_NANOS);
        // Drive the state store directly into auction COLLECTING with a
        // far-future uncross deadline. Driving the state store directly is
        // simpler than going through the STATE_TRANSITION wire path for a
        // freeze-window test that needs to control deadline timing relative
        // to System.nanoTime().
        f.stateStore.transition(TradingState.INTRADAY_AUCTION, AuctionSubPhase.COLLECTING);
        f.stateStore.setAuctionUncrossDeadlineNanos(System.nanoTime() + FAR_FUTURE_DELTA_NANOS);
        f.sessionTransport.clear();

        f.processor.processCommand(f.nextSeqNo++, limitBuy(101L, 100L, 10));

        // Accepted as ExecType=NEW; not a freeze reject.
        assertThat(f.sessionTransport.events).anyMatch(
                e -> e.execType() == ExecType.NEW.wireValue() && e.orderId() == 101L);
    }

    @Test
    @DisplayName("should reject new order when inside freeze window with ord rej reason 4")
    void shouldRejectNewOrderWhenInsideFreezeWindowWithOrdRejReason4() {
        Fixture f = new Fixture(FREEZE_WINDOW_NANOS, FREEZE_WINDOW_NANOS);
        // Move into auction COLLECTING with a deadline 1ms away — well inside
        // the 5ms freeze window. (See comment in the prior test re: direct
        // state-store mutation vs the wire-encoding latent bug.)
        f.stateStore.transition(TradingState.INTRADAY_AUCTION, AuctionSubPhase.COLLECTING);
        f.stateStore.setAuctionUncrossDeadlineNanos(System.nanoTime() + ONE_MILLI_NANOS);
        f.sessionTransport.clear();

        f.processor.processCommand(f.nextSeqNo++, limitBuy(102L, 100L, 10));

        // OrdRejReason=4 mapping happens at the FIX session layer; matching
        // layer reports ExecType=REJECTED only.
        assertThat(f.sessionTransport.events).anyMatch(
                e -> e.execType() == ExecType.REJECTED.wireValue() && e.orderId() == 102L);
        assertThat(f.sessionTransport.events).noneMatch(
                e -> e.execType() == ExecType.NEW.wireValue() && e.orderId() == 102L);
    }

    @Test
    @DisplayName("should accept cancel when outside freeze window")
    void shouldAcceptCancelWhenOutsideFreezeWindow() {
        // Submit while CONTINUOUS so the order rests; then move into COLLECTING
        // outside the freeze window.
        Fixture f = new Fixture(FREEZE_WINDOW_NANOS, FREEZE_WINDOW_NANOS);
        f.processor.processCommand(f.nextSeqNo++, limitBuy(201L, 100L, 10));

        f.stateStore.transition(TradingState.INTRADAY_AUCTION, AuctionSubPhase.COLLECTING);
        f.stateStore.setAuctionUncrossDeadlineNanos(System.nanoTime() + FAR_FUTURE_DELTA_NANOS);
        f.sessionTransport.clear();

        f.processor.processCommand(f.nextSeqNo++, cancel(201L));

        assertThat(f.sessionTransport.events).anyMatch(
                e -> e.execType() == ExecType.CANCELLED.wireValue() && e.orderId() == 201L);
    }

    @Test
    @DisplayName("should reject cancel when inside freeze window with cxl rej reason 99 auction freeze")
    void shouldRejectCancelWhenInsideFreezeWindowWithCxlRejReason99AuctionFreeze() {
        Fixture f = new Fixture(FREEZE_WINDOW_NANOS, FREEZE_WINDOW_NANOS);
        f.processor.processCommand(f.nextSeqNo++, limitBuy(202L, 100L, 10));

        f.stateStore.transition(TradingState.INTRADAY_AUCTION, AuctionSubPhase.COLLECTING);
        f.stateStore.setAuctionUncrossDeadlineNanos(System.nanoTime() + ONE_MILLI_NANOS);
        f.sessionTransport.clear();

        f.processor.processCommand(f.nextSeqNo++, cancel(202L));

        // CxlRejReason=99 with Text "Auction freeze in effect" is a session-layer
        // mapping; matching layer reports ExecType=REJECTED on the cancel path.
        assertThat(f.sessionTransport.events).anyMatch(
                e -> e.execType() == ExecType.REJECTED.wireValue() && e.orderId() == 202L);
        assertThat(f.sessionTransport.events).noneMatch(
                e -> e.execType() == ExecType.CANCELLED.wireValue() && e.orderId() == 202L);
        // T-0219: it is a refusal of the cancel (the order is untouched), with the reason.
        assertThat(f.sessionTransport.events).anyMatch(e -> e.orderId() == 202L
                && e.refusedCommandType() == CommandType.CANCEL.wireValue()
                && e.refusalReason() == RefusalReason.AUCTION_FREEZE.wireValue());
        assertThat(f.orderManager.getState(202L)).as("order still open").isNotNull();
    }

    @Test
    @DisplayName("should reject cancel when sub phase uncrossing regardless of freeze millis with cxl rej reason 99 "
            + "book frozen")
    void shouldRejectCancelWhenSubPhaseUncrossingRegardlessOfFreezeMillisWithCxlRejReason99BookFrozen() {
        // freezeMillis = 0 → freeze gate disabled. UNCROSSING still rejects via
        // the always-true clause in InstrumentStateStore.isCancelFrozen.
        Fixture f = new Fixture(0L, 0L);
        f.processor.processCommand(f.nextSeqNo++, limitBuy(203L, 100L, 10));

        // Move CONTINUOUS -> INTRADAY_AUCTION COLLECTING (legal), then force
        // UNCROSSING via the state store (legal: same state).
        f.processor.processCommand(f.nextSeqNo++,
                stateTransitionTo(TradingState.INTRADAY_AUCTION, AuctionSubPhase.COLLECTING, 0L));
        f.stateStore.transition(TradingState.INTRADAY_AUCTION, AuctionSubPhase.UNCROSSING);
        f.sessionTransport.clear();

        f.processor.processCommand(f.nextSeqNo++, cancel(203L));

        assertThat(f.sessionTransport.events).anyMatch(
                e -> e.execType() == ExecType.REJECTED.wireValue() && e.orderId() == 203L);
        assertThat(f.sessionTransport.events).noneMatch(
                e -> e.execType() == ExecType.CANCELLED.wireValue() && e.orderId() == 203L);
        assertThat(f.sessionTransport.events).anyMatch(e -> e.orderId() == 203L
                && e.refusedCommandType() == CommandType.CANCEL.wireValue()
                && e.refusalReason() == RefusalReason.UNCROSSING.wireValue());
    }

    // T-0035 — verify HALTED/SUSPENDED reject NEW_ORDER at the matching
    // layer (OrdRejReason=4 mapping done at session layer via
    // ExecutionReportBuilder against the REJECTED MatchingEvent).
    @Test
    @DisplayName("should reject new order when instrument halted")
    void shouldRejectNewOrderWhenInstrumentHalted() {
        Fixture f = new Fixture(0L, 0L);
        f.stateStore.transition(TradingState.HALTED, AuctionSubPhase.NONE);
        f.sessionTransport.clear();

        f.processor.processCommand(f.nextSeqNo++, limitBuy(301L, 100L, 10));

        assertThat(f.sessionTransport.events).anyMatch(
                e -> e.execType() == ExecType.REJECTED.wireValue() && e.orderId() == 301L);
        assertThat(f.sessionTransport.events).noneMatch(
                e -> e.execType() == ExecType.NEW.wireValue() && e.orderId() == 301L);
    }

    @Test
    @DisplayName("should reject new order when instrument suspended")
    void shouldRejectNewOrderWhenInstrumentSuspended() {
        Fixture f = new Fixture(0L, 0L);
        f.stateStore.transition(TradingState.SUSPENDED, AuctionSubPhase.NONE);
        f.sessionTransport.clear();

        f.processor.processCommand(f.nextSeqNo++, limitBuy(302L, 100L, 10));

        assertThat(f.sessionTransport.events).anyMatch(
                e -> e.execType() == ExecType.REJECTED.wireValue() && e.orderId() == 302L);
    }

    @Test
    @DisplayName("should accept new order after resume from halt")
    void shouldAcceptNewOrderAfterResumeFromHalt() {
        Fixture f = new Fixture(0L, 0L);
        f.stateStore.transition(TradingState.HALTED, AuctionSubPhase.NONE);
        f.stateStore.transition(TradingState.CONTINUOUS, AuctionSubPhase.NONE);
        f.sessionTransport.clear();

        f.processor.processCommand(f.nextSeqNo++, limitBuy(303L, 100L, 10));

        assertThat(f.sessionTransport.events).anyMatch(
                e -> e.execType() == ExecType.NEW.wireValue() && e.orderId() == 303L);
    }

    // T-0219 — a rejected new order is not a refusal: the marker stays clear.
    @Test
    @DisplayName("rejected new order carries no refusal marker")
    void rejectedNewOrderCarriesNoRefusalMarker() {
        Fixture f = new Fixture(0L, 0L);
        f.stateStore.transition(TradingState.HALTED, AuctionSubPhase.NONE);
        f.sessionTransport.clear();

        f.processor.processCommand(f.nextSeqNo++, limitBuy(401L, 100L, 10));

        assertThat(f.sessionTransport.events).anyMatch(e -> e.orderId() == 401L
                && e.execType() == ExecType.REJECTED.wireValue() && !e.isRequestRefusal());
    }

    // T-0219 — cancel/replace state gating (venue-wide setting).

    @Test
    @DisplayName("gated replace is refused while the instrument is halted and the order is unchanged")
    void gatedReplaceIsRefusedWhileTheInstrumentIsHaltedAndTheOrderIsUnchanged() {
        Fixture f = new Fixture(0L, 0L, true);
        f.processor.processCommand(f.nextSeqNo++, limitBuy(501L, 100L, 10));
        f.stateStore.transition(TradingState.HALTED, AuctionSubPhase.NONE);
        f.sessionTransport.clear();

        f.processor.processCommand(f.nextSeqNo++, MatchingCommandFixtures.cancelReplace(501L, 101L, 10));

        assertThat(f.sessionTransport.events).singleElement().satisfies(e -> {
            assertThat(e.orderId()).isEqualTo(501L);
            assertThat(e.execType()).isEqualTo(ExecType.REJECTED.wireValue());
            assertThat(e.refusedCommandType()).isEqualTo(CommandType.CANCEL_REPLACE.wireValue());
            assertThat(e.refusalReason()).isEqualTo(RefusalReason.TRADING_STATE.wireValue());
        });
        assertThat(f.orderManager.getState(501L).price()).as("price unchanged").isEqualTo(100L);
    }

    @Test
    @DisplayName("gated replace is refused while suspended")
    void gatedReplaceIsRefusedWhileSuspended() {
        Fixture f = new Fixture(0L, 0L, true);
        f.processor.processCommand(f.nextSeqNo++, limitBuy(502L, 100L, 10));
        f.stateStore.transition(TradingState.SUSPENDED, AuctionSubPhase.NONE);
        f.sessionTransport.clear();

        f.processor.processCommand(f.nextSeqNo++, MatchingCommandFixtures.cancelReplace(502L, 101L, 10));

        assertThat(f.sessionTransport.events).anyMatch(e -> e.orderId() == 502L
                && e.refusalReason() == RefusalReason.TRADING_STATE.wireValue());
    }

    @Test
    @DisplayName("gated replace is refused inside a freeze window and while uncrossing")
    void gatedReplaceIsRefusedInsideAFreezeWindowAndWhileUncrossing() {
        Fixture f = new Fixture(FREEZE_WINDOW_NANOS, FREEZE_WINDOW_NANOS, true);
        f.processor.processCommand(f.nextSeqNo++, limitBuy(503L, 100L, 10));
        f.stateStore.transition(TradingState.INTRADAY_AUCTION, AuctionSubPhase.COLLECTING);
        f.stateStore.setAuctionUncrossDeadlineNanos(System.nanoTime() + ONE_MILLI_NANOS);
        f.sessionTransport.clear();

        f.processor.processCommand(f.nextSeqNo++, MatchingCommandFixtures.cancelReplace(503L, 101L, 10));
        assertThat(f.sessionTransport.events).anyMatch(e -> e.orderId() == 503L
                && e.refusedCommandType() == CommandType.CANCEL_REPLACE.wireValue()
                && e.refusalReason() == RefusalReason.AUCTION_FREEZE.wireValue());

        f.stateStore.transition(TradingState.INTRADAY_AUCTION, AuctionSubPhase.UNCROSSING);
        f.sessionTransport.clear();
        f.processor.processCommand(f.nextSeqNo++, MatchingCommandFixtures.cancelReplace(503L, 101L, 10));
        assertThat(f.sessionTransport.events).anyMatch(e -> e.orderId() == 503L
                && e.refusalReason() == RefusalReason.UNCROSSING.wireValue());
    }

    @Test
    @DisplayName("gated replace of a limit order is admitted while an auction collects outside the freeze window")
    void gatedReplaceOfALimitOrderIsAdmittedWhileAnAuctionCollectsOutsideTheFreezeWindow() {
        Fixture f = new Fixture(FREEZE_WINDOW_NANOS, FREEZE_WINDOW_NANOS, true);
        f.processor.processCommand(f.nextSeqNo++, limitBuy(504L, 100L, 10));
        f.stateStore.transition(TradingState.INTRADAY_AUCTION, AuctionSubPhase.COLLECTING);
        f.stateStore.setAuctionUncrossDeadlineNanos(System.nanoTime() + FAR_FUTURE_DELTA_NANOS);
        f.sessionTransport.clear();

        f.processor.processCommand(f.nextSeqNo++, MatchingCommandFixtures.cancelReplace(504L, 101L, 10));

        assertThat(f.sessionTransport.events).anyMatch(
                e -> e.orderId() == 504L && e.execType() == ExecType.REPLACE.wireValue());
        assertThat(f.sessionTransport.events).noneMatch(MatchingEvent::isRequestRefusal);
    }

    @Test
    @DisplayName("ungated replace is admitted in every state")
    void ungatedReplaceIsAdmittedInEveryState() {
        Fixture f = new Fixture(FREEZE_WINDOW_NANOS, FREEZE_WINDOW_NANOS, false);
        f.processor.processCommand(f.nextSeqNo++, limitBuy(505L, 100L, 10));
        f.stateStore.transition(TradingState.HALTED, AuctionSubPhase.NONE);
        f.sessionTransport.clear();

        f.processor.processCommand(f.nextSeqNo++, MatchingCommandFixtures.cancelReplace(505L, 101L, 10));

        assertThat(f.sessionTransport.events).anyMatch(
                e -> e.orderId() == 505L && e.execType() == ExecType.REPLACE.wireValue());
        assertThat(f.sessionTransport.events).noneMatch(MatchingEvent::isRequestRefusal);
        assertThat(f.stateStore.cancelReplaceRefusal(System.nanoTime())).isEqualTo(RefusalReason.NONE);
    }

    @Test
    @DisplayName("replace in continuous trading is never gated")
    void replaceInContinuousTradingIsNeverGated() {
        Fixture f = new Fixture(FREEZE_WINDOW_NANOS, FREEZE_WINDOW_NANOS, true);
        f.processor.processCommand(f.nextSeqNo++, limitBuy(506L, 100L, 10));
        f.sessionTransport.clear();

        f.processor.processCommand(f.nextSeqNo++, MatchingCommandFixtures.cancelReplace(506L, 101L, 10));

        assertThat(f.sessionTransport.events).anyMatch(
                e -> e.orderId() == 506L && e.execType() == ExecType.REPLACE.wireValue());
    }

    /// -------------------------------------------------------------------------
    /// Fixture
    /// -------------------------------------------------------------------------

    private static final class Fixture {
        final InstrumentStateStore stateStore;
        final OrderManager orderManager;
        final ClobMatchingEngine engine;
        final RecordingTransport<MatchingCommand, MatchingEvent> sessionTransport;
        final InstrumentProcessor processor;
        long nextSeqNo;

        @SuppressWarnings("NullAway")
        Fixture(final long newOrderFreezeNanos, final long cancelFreezeNanos) {
            this(newOrderFreezeNanos, cancelFreezeNanos, true);
        }

        @SuppressWarnings("NullAway")
        Fixture(final long newOrderFreezeNanos, final long cancelFreezeNanos, final boolean cancelReplaceGated) {
            stateStore = new InstrumentStateStore(INSTRUMENT_ID, TradingState.CONTINUOUS,
                    newOrderFreezeNanos, cancelFreezeNanos, cancelReplaceGated);

            OrderStatePool statePool = new OrderStatePool(64);
            StopEntryPool stopEntryPool = new StopEntryPool(16);
            @SuppressWarnings("unchecked")
            ArrayDequePool<StopEntry> stopDequePool = new ArrayDequePool<>(16, 4);
            StopList stopList = new StopList(8, 16, stopEntryPool, stopDequePool, 4);

            orderManager = new OrderManager(64, statePool, stopList);
            engine = EngineFixtures.defaultEngine();

            BookChangedBufferPool bookChangedPool = new BookChangedBufferPool(8, 5);
            ClosingPriceStore closingPriceStore = new ClosingPriceStore(4);
            AuctionManager auctionManager = new AuctionManager(
                    MaxVolumeAuctionStrategy.INSTANCE, closingPriceStore, INSTRUMENT_ID);
            PostCloseManager postCloseManager = new PostCloseManager(
                    PostCloseMode.NO_ENTRY, closingPriceStore);

            sessionTransport = new RecordingTransport<>();
            @SuppressWarnings("unchecked")
            Transport<MatchingCommand, MatchingEvent>[] sessionTransports = new Transport[4];
            Arrays.fill(sessionTransports, sessionTransport);

            Transport<MatchingCommand, MatchingEvent> inboundStub = new NoopTransport<>();
            Transport<?, BookChanged> marketDataStub = null;

            processor = new InstrumentProcessor(
                    INSTRUMENT_ID,
                    orderManager,
                    engine,
                    stopList,
                    bookChangedPool,
                    stateStore,
                    auctionManager,
                    null,
                    postCloseManager,
                    closingPriceStore,
                    PostCloseMode.NO_ENTRY,
                    inboundStub,
                    sessionTransports,
                    marketDataStub,
                    null,
                    new TestSyntheticMatchingCommand(),
                    null, null,
                    null,
                    EntryPolicy.STRICT,
                    256);

            nextSeqNo = 1;
        }
    }

    /// -------------------------------------------------------------------------
    /// Builders
    /// -------------------------------------------------------------------------

    private static MutableMatchingCommand limitBuy(final long orderId, final long price, final long qty) {
        return new MutableMatchingCommand()
                .commandType(CommandType.NEW_ORDER.wireValue())
                .sessionId(1)
                .instrumentId(INSTRUMENT_ID)
                .orderId(orderId)
                .side(0)
                .orderType(0)
                .price(price)
                .quantity(qty)
                .accountId(1)
                .firmId(1)
                .clOrdId("BUY-" + orderId);
    }

    private static MutableMatchingCommand cancel(final long orderId) {
        return new MutableMatchingCommand()
                .commandType(CommandType.CANCEL.wireValue())
                .sessionId(1)
                .instrumentId(INSTRUMENT_ID)
                .orderId(orderId);
    }

    /// Encodes (target, subPhase, deadlineNanos) into a STATE_TRANSITION
    /// command per the wire protocol used by InstrumentProcessor:
    ///   quantity        = TradingState ordinal
    ///   displayQuantity = AuctionSubPhase ordinal + 1 (sentinel encoding;
    ///                     0 means "not set / NONE")
    ///   price           = uncross deadline (nanoseconds)
    private static MutableMatchingCommand stateTransitionTo(final TradingState target,
                                                            final AuctionSubPhase subPhase,
                                                            final long deadlineNanos) {
        return new MutableMatchingCommand()
                .commandType(CommandType.STATE_TRANSITION.wireValue())
                .instrumentId(INSTRUMENT_ID)
                .quantity(target.ordinal())
                .displayQuantity(subPhase.ordinal() + 1L)
                .price(deadlineNanos);
    }

    /// -------------------------------------------------------------------------
    /// Test transports (shared fixture-style copy)
    /// -------------------------------------------------------------------------

    private static final class RecordingTransport<C, E> implements Transport<C, E> {
        final List<MatchingEvent> events = new ArrayList<>();

        @Override public boolean send(final C commandOrEvent) {
            events.add(snapshot((MatchingEvent) (Object) commandOrEvent));
            return true;
        }

        @Override public @Nullable E poll() { return null; }
        @Override public int drain(final Consumer<E> handler, final int limit) { return 0; }
        @Override public void close() {}

        void clear() { events.clear(); }
    }

    private static MatchingEvent snapshot(final MatchingEvent src) {
        ClobMatchingEngine.MutableMatchingEventImpl copy =
                new ClobMatchingEngine.MutableMatchingEventImpl();
        copy.eventType(src.eventType())
            .orderId(src.orderId())
            .execType(src.execType())
            .fillPrice(src.fillPrice())
            .fillQuantity(src.fillQuantity())
            .leavesQuantity(src.leavesQuantity())
            .cumulativeQuantity(src.cumulativeQuantity())
            .eventSeqNo(src.eventSeqNo())
            .receiptTimestampNs(src.receiptTimestampNs())
            .executionTimestampNs(src.executionTimestampNs())
            .clOrdId(src.clOrdId())
            .refusal(src.refusedCommandType(), src.refusalReason());
        return copy;
    }

    private static final class NoopTransport<C, E> implements Transport<C, E> {
        @Override public boolean send(final C command) { return true; }
        @Override public @Nullable E poll() { return null; }
        @Override public int drain(final Consumer<E> handler, final int limit) { return 0; }
        @Override public void close() {}
    }

    private static final class TestSyntheticMatchingCommand implements SyntheticMatchingCommand {
        private int commandType;
        private int sessionId;
        private int instrumentId;
        private long orderId;
        private int side;
        private int orderType;
        private int accountId;
        private int firmId;
        private long price;
        private long stopPrice;
        private long quantity;
        private long displayQuantity;
        private long minQuantity;
        private long receiptTimestampNs;
        private String clOrdId = "";

        @Override public int commandType() { return commandType; }
        @Override public int sessionId() { return sessionId; }
        @Override public int instrumentId() { return instrumentId; }
        @Override public long orderId() { return orderId; }
        @Override public int side() { return side; }
        @Override public int orderType() { return orderType; }
        @Override public int accountId() { return accountId; }
        @Override public int firmId() { return firmId; }
        @Override public long price() { return price; }
        @Override public long stopPrice() { return stopPrice; }
        @Override public long quantity() { return quantity; }
        @Override public long displayQuantity() { return displayQuantity; }
        @Override public long minQuantity() { return minQuantity; }
        @Override public long receiptTimestampNs() { return receiptTimestampNs; }
        @Override public String clOrdId() { return clOrdId; }

        @Override public TestSyntheticMatchingCommand commandType(final int v) { this.commandType = v; return this; }
        @Override public TestSyntheticMatchingCommand sessionId(final int v) { this.sessionId = v; return this; }
        @Override public TestSyntheticMatchingCommand instrumentId(final int v) { this.instrumentId = v; return this; }
        @Override public TestSyntheticMatchingCommand orderId(final long v) { this.orderId = v; return this; }
        @Override public TestSyntheticMatchingCommand side(final int v) { this.side = v; return this; }
        @Override public TestSyntheticMatchingCommand orderType(final int v) { this.orderType = v; return this; }
        @Override public TestSyntheticMatchingCommand accountId(final int v) { this.accountId = v; return this; }
        @Override public TestSyntheticMatchingCommand firmId(final int v) { this.firmId = v; return this; }
        @Override public TestSyntheticMatchingCommand price(final long v) { this.price = v; return this; }
        @Override public TestSyntheticMatchingCommand stopPrice(final long v) { this.stopPrice = v; return this; }
        @Override public TestSyntheticMatchingCommand quantity(final long v) { this.quantity = v; return this; }
        @Override public TestSyntheticMatchingCommand displayQuantity(final long v) {
            this.displayQuantity = v; return this;
        }
        @Override public TestSyntheticMatchingCommand minQuantity(final long v) { this.minQuantity = v; return this; }
        @Override public TestSyntheticMatchingCommand receiptTimestampNs(final long v) {
            this.receiptTimestampNs = v;
            return this;
        }
        @Override public TestSyntheticMatchingCommand clOrdId(final String v) {
            this.clOrdId = v != null ? v : "";
            return this;
        }

        @Override public void reset() {
            commandType = 0; sessionId = 0; instrumentId = 0; orderId = 0;
            side = 0; orderType = 0; accountId = 0; firmId = 0;
            price = 0; stopPrice = 0; quantity = 0; displayQuantity = 0;
            minQuantity = 0; receiptTimestampNs = 0; clOrdId = "";
        }
    }
}
