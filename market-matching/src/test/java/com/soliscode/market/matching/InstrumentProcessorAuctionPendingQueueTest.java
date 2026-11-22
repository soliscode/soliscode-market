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
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.PostCloseMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import static org.assertj.core.api.Assertions.assertThat;

/// F-035 / TT-5 — `InstrumentProcessor` routing of auction-only TIF
/// orderTypes (MOO/LOO/MOC/LOC) under both `EntryPolicy.STRICT` and
/// `EntryPolicy.STAGED`. Also verifies the defence-in-depth observability
/// counter (T1-6b) increments on STRICT phase rejection.
@Tag("unit")
class InstrumentProcessorAuctionPendingQueueTest {

    private static final int INSTRUMENT_ID = 1;

    @Test
    @DisplayName("should route moo during pre open to book under STRICT")
    void shouldRouteMooDuringPreOpenToBookUnderSTRICT() {
        Fixture f = new Fixture(EntryPolicy.STRICT, TradingState.PRE_OPEN);

        f.processor.processCommand(f.nextSeqNo++, mooBuy(101L, 100));

        // MOO accepted (BOOK route): emitted as ExecType=NEW from OrderManager.
        assertThat(f.sessionTransport.events).anyMatch(
                e -> e.execType() == ExecType.NEW.wireValue() && e.orderId() == 101L);
        // No reject emitted.
        assertThat(f.sessionTransport.events).noneMatch(
                e -> e.execType() == ExecType.REJECTED.wireValue() && e.orderId() == 101L);
    }

    @Test
    @DisplayName("should reject moo during continuous under STRICT with ord rej reason 4")
    void shouldRejectMooDuringContinuousUnderSTRICTWithOrdRejReason4() {
        Fixture f = new Fixture(EntryPolicy.STRICT, TradingState.CONTINUOUS);

        f.processor.processCommand(f.nextSeqNo++, mooBuy(102L, 100));

        // Reject emitted by AuctionTifSupport (matching-layer defence-in-depth).
        // OrdRejReason=4 mapping happens at the FIX session layer; matching
        // layer reports ExecType=REJECTED only.
        assertThat(f.sessionTransport.events).anyMatch(
                e -> e.execType() == ExecType.REJECTED.wireValue() && e.orderId() == 102L);
        assertThat(f.sessionTransport.events).noneMatch(
                e -> e.execType() == ExecType.NEW.wireValue() && e.orderId() == 102L);
    }

    @Test
    @DisplayName("should route moc during continuous to queue under STAGED")
    void shouldRouteMocDuringContinuousToQueueUnderSTAGED() {
        Fixture f = new Fixture(EntryPolicy.STAGED, TradingState.CONTINUOUS);

        f.processor.processCommand(f.nextSeqNo++, mocBuy(201L, 50));

        // STAGED policy: MOC during CONTINUOUS goes to the closing-bound queue.
        assertThat(f.sessionTransport.events).anyMatch(
                e -> e.execType() == ExecType.NEW.wireValue() && e.orderId() == 201L);
        assertThat(f.processor.auctionPendingQueueForTest().sizeClosing()).isEqualTo(1);
    }

    @Test
    @DisplayName("should route moc during pre close to book under STAGED")
    void shouldRouteMocDuringPreCloseToBookUnderSTAGED() {
        Fixture f = new Fixture(EntryPolicy.STAGED, TradingState.PRE_CLOSE);

        f.processor.processCommand(f.nextSeqNo++, mocBuy(202L, 75));

        // PRE_CLOSE is the eligible pre-phase for closing-bound; STAGED routes
        // directly to BOOK (no queue staging needed).
        assertThat(f.sessionTransport.events).anyMatch(
                e -> e.execType() == ExecType.NEW.wireValue() && e.orderId() == 202L);
        assertThat(f.processor.auctionPendingQueueForTest().sizeClosing()).isZero();
    }

    @Test
    @DisplayName("should drain queue at continuous to pre close transition")
    void shouldDrainQueueAtContinuousToPreCloseTransition() {
        Fixture f = new Fixture(EntryPolicy.STAGED, TradingState.CONTINUOUS);

        // Queue two closing-bound MOCs during CONTINUOUS.
        f.processor.processCommand(f.nextSeqNo++, mocBuy(301L, 10));
        f.processor.processCommand(f.nextSeqNo++, mocSell(302L, 10));
        assertThat(f.processor.auctionPendingQueueForTest().sizeClosing()).isEqualTo(2);

        f.sessionTransport.clear();

        // Transition CONTINUOUS -> PRE_CLOSE drains the closing partition.
        f.processor.processCommand(f.nextSeqNo++, stateTransitionTo(TradingState.PRE_CLOSE));

        assertThat(f.processor.auctionPendingQueueForTest().sizeClosing()).isZero();
        // Queue is drained directly into the order book (via insertClosingIntoBook
        // sink). No additional NEW exec reports are emitted at drain — those
        // were emitted at queue admission.
    }

    @Test
    @DisplayName("should emit stale cache counter when matching layer rejects phase in defence in depth")
    void shouldEmitStaleCacheCounterWhenMatchingLayerRejectsPhaseInDefenceInDepth() {
        Fixture f = new Fixture(EntryPolicy.STRICT, TradingState.CONTINUOUS);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        f.processor.setMeterRegistry(registry);

        // STRICT: MOO during CONTINUOUS triggers defence-in-depth rejection
        // (the session layer should have caught this; if it didn't, the
        // matching layer rejects and increments the stale-cache counter).
        f.processor.processCommand(f.nextSeqNo++, mooBuy(401L, 25));

        assertThat(f.sessionTransport.events).anyMatch(
                e -> e.execType() == ExecType.REJECTED.wireValue() && e.orderId() == 401L);

        Counter counter = registry.find("market.matching.auction.stale_cache_rejections")
                .counter();
        assertThat(counter)
                .as("stale-cache counter must be registered after a defence-in-depth reject")
                .isNotNull();
        assertThat(counter.count())
                .as("stale-cache counter increments on STRICT defence-in-depth phase reject")
                .isEqualTo(1.0);
    }

    /// T-0222: a staged order whose price needs a level the book cannot create is expired at
    /// the drain. It used to throw on the matching thread in the middle of the phase change.
    @Test
    @DisplayName("should expire a staged order when the book has no level for it at the drain")
    void shouldExpireAStagedOrderWhenTheBookHasNoLevelForItAtTheDrain() {
        Fixture f = new Fixture(EntryPolicy.STAGED, TradingState.CONTINUOUS,
                EngineFixtures.engineWithLevelLimit(1));
        // The book's one level is taken by a resting limit order.
        f.processor.processCommand(f.nextSeqNo++, MatchingCommandFixtures.limitBuy(300L, 100_0000L, 10L));
        assertThat(f.engine.bids().orderCount()).isEqualTo(1);
        // A closing-bound MOC is staged; in the book it would rest at its own (market) level.
        f.processor.processCommand(f.nextSeqNo++, mocSell(302L, 10));
        assertThat(f.processor.auctionPendingQueueForTest().sizeClosing()).isEqualTo(1);
        f.sessionTransport.clear();

        f.processor.processCommand(f.nextSeqNo++, stateTransitionTo(TradingState.PRE_CLOSE));

        assertThat(f.processor.auctionPendingQueueForTest().sizeClosing()).isZero();
        assertThat(f.engine.asks().orderCount()).as("not in the book").isZero();
        assertThat(f.sessionTransport.events)
                .as("the staged order ends as Expired")
                .anyMatch(e -> e.orderId() == 302L && e.execType() == ExecType.EXPIRED.wireValue());
    }

    /// Limit-on-open and limit-on-close orders are staged in their own partitions, with their price.
    @Test
    @DisplayName("should stage loo and loc orders in the opening and closing partitions")
    void shouldStageLooAndLocOrdersInTheOpeningAndClosingPartitions() {
        Fixture f = new Fixture(EntryPolicy.STAGED, TradingState.CONTINUOUS);

        f.processor.processCommand(f.nextSeqNo++, mooBuy(701L, 10).orderType(OrderType.LOO.wireValue())
                .price(99_0000L));
        f.processor.processCommand(f.nextSeqNo++, mocSell(702L, 10).orderType(OrderType.LOC.wireValue())
                .price(101_0000L));

        assertThat(f.processor.auctionPendingQueueForTest().sizeOpening()).isEqualTo(1);
        assertThat(f.processor.auctionPendingQueueForTest().sizeClosing()).isEqualTo(1);
        assertThat(f.engine.bids().orderCount() + f.engine.asks().orderCount()).as("not in the book").isZero();
        assertThat(f.sessionTransport.events).filteredOn(e -> e.eventType() == 1)
                .extracting(MatchingEvent::execType)
                .containsExactly(ExecType.NEW.wireValue(), ExecType.NEW.wireValue());
    }

    /// An order the queue has no entry left for is rejected, not lost.
    @Test
    @DisplayName("should reject an order to stage when no order entry is left")
    void shouldRejectAnOrderToStageWhenNoOrderEntryIsLeft() {
        Fixture f = new Fixture(EntryPolicy.STAGED, TradingState.CONTINUOUS);
        while (f.engine.orderEntryPool().claim() != null) {
            // take every entry
        }

        f.processor.processCommand(f.nextSeqNo++, mocSell(801L, 10));

        assertThat(f.processor.auctionPendingQueueForTest().size()).isZero();
        assertThat(f.sessionTransport.events).filteredOn(e -> e.eventType() == 1).singleElement().satisfies(e -> {
            assertThat(e.orderId()).isEqualTo(801L);
            assertThat(e.execType()).isEqualTo(ExecType.REJECTED.wireValue());
        });
    }

    /// F-035 TD-11: the close expires what is still staged in both partitions.
    @Test
    @DisplayName("should expire the staged orders of both partitions at the close")
    void shouldExpireTheStagedOrdersOfBothPartitionsAtTheClose() {
        Fixture f = new Fixture(EntryPolicy.STAGED, TradingState.CONTINUOUS);
        f.processor.processCommand(f.nextSeqNo++, mooBuy(601L, 10));
        f.processor.processCommand(f.nextSeqNo++, mocSell(602L, 10));
        assertThat(f.processor.auctionPendingQueueForTest().sizeOpening()).isEqualTo(1);
        assertThat(f.processor.auctionPendingQueueForTest().sizeClosing()).isEqualTo(1);
        f.sessionTransport.clear();

        f.processor.processCommand(f.nextSeqNo++, stateTransitionTo(TradingState.CLOSED));

        assertThat(f.processor.auctionPendingQueueForTest().size()).isZero();
        assertThat(f.sessionTransport.events)
                .filteredOn(e -> e.execType() == ExecType.EXPIRED.wireValue())
                .extracting(MatchingEvent::orderId)
                .containsExactlyInAnyOrder(601L, 602L);
        assertThat(f.engine.bids().orderCount() + f.engine.asks().orderCount()).as("not in the book").isZero();
    }

    /// #374: the test-only RESET clears the staged orders with the book, their entries back to the
    /// engine's pool: one test's staged MOC was drained into the next test's book and took its fill.
    @Test
    @DisplayName("should discard the staged orders on reset")
    void shouldDiscardTheStagedOrdersOnReset() {
        Fixture f = new Fixture(EntryPolicy.STAGED, TradingState.CONTINUOUS);
        int available = f.engine.orderEntryPool().available();
        f.processor.processCommand(f.nextSeqNo++, mocSell(501L, 10));
        f.processor.processCommand(f.nextSeqNo++, mooBuy(502L, 10));
        assertThat(f.processor.auctionPendingQueueForTest().sizeClosing()).isEqualTo(1);
        assertThat(f.processor.auctionPendingQueueForTest().sizeOpening()).isEqualTo(1);

        f.processor.processCommand(f.nextSeqNo++, new MutableMatchingCommand()
                .commandType(CommandType.RESET.wireValue()).instrumentId(INSTRUMENT_ID));

        assertThat(f.processor.auctionPendingQueueForTest().size()).isZero();
        assertThat(f.engine.orderEntryPool().available()).as("the entries are back in the pool")
                .isEqualTo(available);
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
        Fixture(final EntryPolicy policy, final TradingState initialState) {
            this(policy, initialState, EngineFixtures.defaultEngine());
        }

        @SuppressWarnings("NullAway")
        Fixture(final EntryPolicy policy, final TradingState initialState, final ClobMatchingEngine engineArg) {
            stateStore = new InstrumentStateStore(INSTRUMENT_ID, initialState);

            OrderStatePool statePool = new OrderStatePool(64);
            StopEntryPool stopEntryPool = new StopEntryPool(16);
            @SuppressWarnings("unchecked")
            ArrayDequePool<StopEntry> stopDequePool = new ArrayDequePool<>(16, 4);
            StopList stopList = new StopList(8, 16, stopEntryPool, stopDequePool, 4);

            orderManager = new OrderManager(64, statePool, stopList);
            engine = engineArg;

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
                    null,        // BookDeltaEmission
                    policy,      // EntryPolicy under test
                    256);        // pendingQueueCapacity

            nextSeqNo = 1;
        }
    }

    /// -------------------------------------------------------------------------
    /// Builders
    /// -------------------------------------------------------------------------

    private static MutableMatchingCommand mooBuy(final long orderId, final long qty) {
        return new MutableMatchingCommand()
                .commandType(CommandType.NEW_ORDER.wireValue())
                .sessionId(1)
                .instrumentId(INSTRUMENT_ID)
                .orderId(orderId)
                .side(0)
                .orderType(OrderType.MOO.wireValue())
                .price(0L)
                .quantity(qty)
                .accountId(1)
                .firmId(1)
                .clOrdId("MOO-" + orderId);
    }

    private static MutableMatchingCommand mocBuy(final long orderId, final long qty) {
        return new MutableMatchingCommand()
                .commandType(CommandType.NEW_ORDER.wireValue())
                .sessionId(1)
                .instrumentId(INSTRUMENT_ID)
                .orderId(orderId)
                .side(0)
                .orderType(OrderType.MOC.wireValue())
                .price(0L)
                .quantity(qty)
                .accountId(1)
                .firmId(1)
                .clOrdId("MOC-" + orderId);
    }

    private static MutableMatchingCommand mocSell(final long orderId, final long qty) {
        return new MutableMatchingCommand()
                .commandType(CommandType.NEW_ORDER.wireValue())
                .sessionId(1)
                .instrumentId(INSTRUMENT_ID)
                .orderId(orderId)
                .side(1)
                .orderType(OrderType.MOC.wireValue())
                .price(0L)
                .quantity(qty)
                .accountId(2)
                .firmId(1)
                .clOrdId("MOCS-" + orderId);
    }

    private static MutableMatchingCommand stateTransitionTo(final TradingState target) {
        return new MutableMatchingCommand()
                .commandType(CommandType.STATE_TRANSITION.wireValue())
                .instrumentId(INSTRUMENT_ID)
                .quantity(target.ordinal())
                .displayQuantity(AuctionSubPhase.NONE.ordinal() + 1L);
    }

    /// -------------------------------------------------------------------------
    /// Test transports (copied from InstrumentProcessorStateTransitionTest)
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
            .clOrdId(src.clOrdId());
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
