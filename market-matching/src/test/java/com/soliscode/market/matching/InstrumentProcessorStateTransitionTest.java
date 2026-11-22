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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.PostCloseMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for `InstrumentProcessor` state-transition handling and the
/// pre-order state guard.
///
/// Covers: STATE_TRANSITION command applies via handleStateTransition,
/// NEW_ORDER rejected when isBookFrozen() is true (HALTED), CANCEL accepted
/// when book is frozen (PH-9), and pending state transition deferred while
/// in auction UNCROSSING.
///
/// Phase 2.1 of the system test coverage plan.
@Tag("unit")
class InstrumentProcessorStateTransitionTest {

    private static final int INSTRUMENT_ID = 1;

    private InstrumentStateStore stateStore;
    private OrderManager orderManager;
    private ClobMatchingEngine engine;
    private RecordingTransport<MatchingCommand, MatchingEvent> sessionTransport;
    private InstrumentProcessor processor;
    private long nextSeqNo;

    @BeforeEach
    @SuppressWarnings("NullAway")
    void setUp() {
        stateStore = new InstrumentStateStore(INSTRUMENT_ID, TradingState.CONTINUOUS);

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
                null,            // CircuitBreakerMonitor disabled
                postCloseManager,
                closingPriceStore,
                PostCloseMode.NO_ENTRY,
                inboundStub,
                sessionTransports,
                marketDataStub,
                null,            // LeaseManager null = always considered held
                new TestSyntheticMatchingCommand(),
                null,            // EventLogWriter (Topology A)
                null);           // WatermarkStore (Topology A)

        nextSeqNo = 1;
    }

    @Test
    @DisplayName("should transition state when state transition command received")
    void shouldTransitionStateWhenStateTransitionCommandReceived() {
        assertThat(stateStore.getState()).isEqualTo(TradingState.CONTINUOUS);

        processor.processCommand(nextSeqNo++, stateTransitionTo(TradingState.HALTED));

        assertThat(stateStore.getState()).isEqualTo(TradingState.HALTED);
        assertThat(stateStore.isBookFrozen()).isTrue();
    }

    @Test
    @DisplayName("should reject new order when state is halted")
    void shouldRejectNewOrderWhenStateIsHalted() {
        processor.processCommand(nextSeqNo++, stateTransitionTo(TradingState.HALTED));
        sessionTransport.clear();

        MutableMatchingCommand newOrder = MatchingCommandFixtures.limitBuy(101L, 100_0000L, 10);
        processor.processCommand(nextSeqNo++, newOrder);

        assertThat(sessionTransport.events).hasSize(1);
        MatchingEvent rejected = sessionTransport.events.get(0);
        assertThat(rejected.execType()).isEqualTo(ExecType.REJECTED.wireValue());
        assertThat(rejected.orderId()).isEqualTo(101L);
        assertThat(orderManager.liveOrderCount()).isZero();
    }

    @Test
    @DisplayName("should accept cancel when state is halted")
    void shouldAcceptCancelWhenStateIsHalted() {
        // Submit a resting order while CONTINUOUS
        processor.processCommand(nextSeqNo++,
                MatchingCommandFixtures.limitBuy(202L, 90_0000L, 5));
        assertThat(orderManager.liveOrderCount()).isEqualTo(1);

        // Halt the instrument
        processor.processCommand(nextSeqNo++, stateTransitionTo(TradingState.HALTED));
        assertThat(stateStore.isBookFrozen()).isTrue();
        sessionTransport.clear();

        // Cancel must still be honored — guard only applies to NEW_ORDER
        processor.processCommand(nextSeqNo++, MatchingCommandFixtures.cancel(202L));

        assertThat(orderManager.liveOrderCount()).isZero();
        assertThat(sessionTransport.events).anyMatch(
                e -> e.execType() == ExecType.CANCELLED.wireValue() && e.orderId() == 202L);
    }

    @Test
    @DisplayName("should resume order entry when halted then continuous")
    void shouldResumeOrderEntryWhenHaltedThenContinuous() {
        processor.processCommand(nextSeqNo++, stateTransitionTo(TradingState.HALTED));
        processor.processCommand(nextSeqNo++, stateTransitionTo(TradingState.CONTINUOUS));
        assertThat(stateStore.getState()).isEqualTo(TradingState.CONTINUOUS);
        sessionTransport.clear();

        processor.processCommand(nextSeqNo++,
                MatchingCommandFixtures.limitBuy(303L, 95_0000L, 7));

        assertThat(orderManager.liveOrderCount()).isEqualTo(1);
        assertThat(sessionTransport.events).anyMatch(
                e -> e.execType() == ExecType.NEW.wireValue() && e.orderId() == 303L);
    }

    @Test
    @DisplayName("should defer state transition when in auction uncrossing")
    void shouldDeferStateTransitionWhenInAuctionUncrossing() {
        // Move into OPENING_AUCTION via the legal CONTINUOUS path:
        // CONTINUOUS → INTRADAY_AUCTION (any auction state freezes only when UNCROSSING).
        // Use INTRADAY_AUCTION since CONTINUOUS → OPENING_AUCTION is illegal.
        processor.processCommand(nextSeqNo++, stateTransitionTo(TradingState.INTRADAY_AUCTION));
        // Force UNCROSSING sub-phase directly (legal: state == state).
        stateStore.transition(TradingState.INTRADAY_AUCTION, AuctionSubPhase.UNCROSSING);
        assertThat(stateStore.isBookFrozen()).isTrue();

        // Send a STATE_TRANSITION targeting CONTINUOUS while frozen — must be deferred.
        processor.processCommand(nextSeqNo++, stateTransitionTo(TradingState.CONTINUOUS));

        // State remains INTRADAY_AUCTION (deferred); the transition is held in
        // pendingStateTransition until the auction uncross completes.
        assertThat(stateStore.getState()).isEqualTo(TradingState.INTRADAY_AUCTION);
        assertThat(stateStore.getSubPhase()).isEqualTo(AuctionSubPhase.UNCROSSING);
    }

    @Test
    @DisplayName("should apply halt immediately when in auction uncrossing")
    void shouldApplyHaltImmediatelyWhenInAuctionUncrossing() {
        // Frozen-book guard should still let HALTED/SUSPENDED through (per
        // handleStateTransition: only non-HALTED/SUSPENDED targets defer).
        processor.processCommand(nextSeqNo++, stateTransitionTo(TradingState.INTRADAY_AUCTION));
        stateStore.transition(TradingState.INTRADAY_AUCTION, AuctionSubPhase.UNCROSSING);

        processor.processCommand(nextSeqNo++, stateTransitionTo(TradingState.HALTED));

        assertThat(stateStore.getState()).isEqualTo(TradingState.HALTED);
    }

    /// -------------------------------------------------------------------------
    /// Sub-phase wire encoding (sentinel: ordinal + 1)
    /// -------------------------------------------------------------------------
    ///
    /// `STATE_TRANSITION` carries the AuctionSubPhase as `displayQuantity =
    /// ordinal + 1`. Wire 0 means "not set / NONE" so a default-zero command
    /// is unambiguous regardless of the underlying enum declaration order.

    @Test
    @DisplayName("should decode collecting sub phase when display quantity is one")
    void shouldDecodeCollectingSubPhaseWhenDisplayQuantityIsOne() {
        // CONTINUOUS -> INTRADAY_AUCTION COLLECTING via the wire path.
        processor.processCommand(nextSeqNo++,
                stateTransitionWithSubPhase(TradingState.INTRADAY_AUCTION, /* wire */ 1L));

        assertThat(stateStore.getState()).isEqualTo(TradingState.INTRADAY_AUCTION);
        assertThat(stateStore.getSubPhase()).isEqualTo(AuctionSubPhase.COLLECTING);
    }

    @Test
    @DisplayName("should decode uncrossing sub phase when display quantity is two")
    void shouldDecodeUncrossingSubPhaseWhenDisplayQuantityIsTwo() {
        processor.processCommand(nextSeqNo++,
                stateTransitionWithSubPhase(TradingState.INTRADAY_AUCTION, /* wire */ 1L));
        // Same-state transition to UNCROSSING. The handler runs the auction
        // synchronously and auto-transitions back to CONTINUOUS — observing
        // that auto-transition is the ground truth that UNCROSSING was
        // decoded (otherwise nothing would have happened and the state
        // would still be INTRADAY_AUCTION COLLECTING).
        processor.processCommand(nextSeqNo++,
                stateTransitionWithSubPhase(TradingState.INTRADAY_AUCTION, /* wire */ 2L));

        assertThat(stateStore.getState()).isEqualTo(TradingState.CONTINUOUS);
        assertThat(stateStore.getSubPhase()).isEqualTo(AuctionSubPhase.NONE);
    }

    @Test
    @DisplayName("should decode none sub phase when display quantity is zero")
    void shouldDecodeNoneSubPhaseWhenDisplayQuantityIsZero() {
        // displayQuantity defaulting to 0 (the sentinel) decodes as NONE,
        // preserving compatibility with existing fixtures that never set
        // displayQuantity.
        processor.processCommand(nextSeqNo++, stateTransitionTo(TradingState.HALTED));

        assertThat(stateStore.getSubPhase()).isEqualTo(AuctionSubPhase.NONE);
    }

    @Test
    @DisplayName("should decode none sub phase when display quantity is three")
    void shouldDecodeNoneSubPhaseWhenDisplayQuantityIsThree() {
        // Wire 3 = AuctionSubPhase.NONE.ordinal() + 1 (NONE explicitly encoded).
        // Must also land as NONE.
        processor.processCommand(nextSeqNo++,
                stateTransitionWithSubPhase(TradingState.HALTED, /* wire */ 3L));

        assertThat(stateStore.getSubPhase()).isEqualTo(AuctionSubPhase.NONE);
    }

    private static MutableMatchingCommand stateTransitionWithSubPhase(final TradingState target,
                                                                      final long subPhaseWire) {
        return new MutableMatchingCommand()
                .commandType(CommandType.STATE_TRANSITION.wireValue())
                .instrumentId(INSTRUMENT_ID)
                .quantity(target.ordinal())
                .displayQuantity(subPhaseWire);
    }

    /// -------------------------------------------------------------------------
    /// Helpers
    /// -------------------------------------------------------------------------

    private static MutableMatchingCommand stateTransitionTo(final TradingState target) {
        return new MutableMatchingCommand()
                .commandType(CommandType.STATE_TRANSITION.wireValue())
                .instrumentId(INSTRUMENT_ID)
                .quantity(target.ordinal());
    }

    /// Captures all events sent to a session transport. Declared with raw generic
    /// parameters `<C, E>` so the bytecode bridge for `send` erases to
    /// `send(Object)`. Without this, `InstrumentProcessor.routeEvent`'s
    /// unchecked cast from `Transport<MatchingCommand, MatchingEvent>` to
    /// `Transport<MatchingEvent, MatchingCommand>` would trigger a
    /// ClassCastException in the bridge when a `MatchingEvent` is passed
    /// through a transport implementing the concretely-bound `Transport<MatchingCommand, MatchingEvent>`.
    private static final class RecordingTransport<C, E> implements Transport<C, E> {
        final List<MatchingEvent> events = new ArrayList<>();

        @Override public boolean send(final C commandOrEvent) {
            // At call-time this is actually a MatchingEvent (InstrumentProcessor reuses
            // a single mutable instance — snapshot it for assertions).
            events.add(snapshot((MatchingEvent) (Object) commandOrEvent));
            return true;
        }

        @Override public @Nullable E poll() { return null; }
        @Override public int drain(final Consumer<E> handler, final int limit) { return 0; }
        @Override public void close() {}

        void clear() { events.clear(); }
    }

    /// Snapshots a (potentially mutable) MatchingEvent into an immutable holder.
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
            .clOrdId(src.clOrdId());
        return copy;
    }

    /// No-op transport for the inbound slot (we drive processCommand directly).
    private static final class NoopTransport<C, E> implements Transport<C, E> {
        @Override public boolean send(final C command) { return true; }
        @Override public @Nullable E poll() { return null; }
        @Override public int drain(final Consumer<E> handler, final int limit) { return 0; }
        @Override public void close() {}
    }

    /// Test-only SyntheticMatchingCommand implementation (the production impl lives in market-app).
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
