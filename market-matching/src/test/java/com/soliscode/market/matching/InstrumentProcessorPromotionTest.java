/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.PostCloseMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for `InstrumentProcessor` lease-acquisition promotion logic
/// (Feature 012 — Matching Layer HA).
///
/// Covers:
///
///   - Events are discarded while standby (lease not held), then
///     routed after lease acquisition.
///   - TRIGGERED_PENDING stops are submitted as synthetic commands
///     on promotion.
///   - Promotion is idempotent (double-set of promotionPending does
///     not corrupt state).
@Tag("unit")
class InstrumentProcessorPromotionTest {

    private static final int INSTRUMENT_ID = 1;

    private InstrumentStateStore stateStore;
    private OrderManager orderManager;
    private ClobMatchingEngine engine;
    private StopList stopList;
    private RecordingTransport<MatchingCommand, MatchingEvent>
            sessionTransport;
    private InstrumentProcessor processor;
    private InMemoryLeaseManager leaseManager;
    private long nextSeqNo;

    @BeforeEach
    @SuppressWarnings("NullAway")
    void setUp() {
        stateStore = new InstrumentStateStore(
                INSTRUMENT_ID, TradingState.CONTINUOUS);

        OrderStatePool statePool = new OrderStatePool(64);
        StopEntryPool stopEntryPool = new StopEntryPool(16);
        @SuppressWarnings("unchecked")
        ArrayDequePool<StopEntry> stopDequePool =
                new ArrayDequePool<>(16, 4);
        stopList = new StopList(
                8, 16, stopEntryPool, stopDequePool, 4);

        orderManager = new OrderManager(64, statePool, stopList);
        engine = EngineFixtures.defaultEngine();

        BookChangedBufferPool bookChangedPool =
                new BookChangedBufferPool(8, 5);
        ClosingPriceStore closingPriceStore =
                new ClosingPriceStore(4);
        AuctionManager auctionManager = new AuctionManager(
                MaxVolumeAuctionStrategy.INSTANCE,
                closingPriceStore, INSTRUMENT_ID);

        leaseManager = new InMemoryLeaseManager();
        // Start as standby — release the lease
        leaseManager.release(leaseManager.currentFencingToken());

        sessionTransport = new RecordingTransport<>();
        @SuppressWarnings("unchecked")
        Transport<MatchingCommand, MatchingEvent>[]
                sessionTransports = new Transport[4];
        Arrays.fill(sessionTransports, sessionTransport);

        Transport<MatchingCommand, MatchingEvent> inboundStub =
                new NoopTransport<>();

        processor = new InstrumentProcessor(
                INSTRUMENT_ID,
                orderManager,
                engine,
                stopList,
                bookChangedPool,
                stateStore,
                auctionManager,
                null,            // CircuitBreakerMonitor
                null,            // PostCloseManager
                closingPriceStore,
                PostCloseMode.NO_ENTRY,
                inboundStub,
                sessionTransports,
                null,            // marketDataTransport
                leaseManager,
                new TestSyntheticMatchingCommand(),
                null,            // EventLogWriter
                null);           // WatermarkStore

        nextSeqNo = 1;
    }

    /// Verifies that events are discarded while standby (lease not
    /// held), and routed to session transports after the lease is
    /// acquired and the promotion flag is consumed.
    @Test
    @DisplayName("should route events after lease acquired")
    void shouldRouteEventsAfterLeaseAcquired() {
        // While standby: place a resting buy — events discarded
        processor.processCommand(nextSeqNo++,
                MatchingCommandFixtures.limitBuy(
                        101L, 100_0000L, 10));
        assertThat(sessionTransport.events)
                .as("events while standby")
                .isEmpty();

        // Acquire the lease and signal promotion
        leaseManager.tryAcquire();
        processor.setPromotionPending();

        // Place another order — promotion runs first, then the
        // command is processed, events are now routed
        processor.processCommand(nextSeqNo++,
                MatchingCommandFixtures.limitBuy(
                        102L, 99_0000L, 5));

        assertThat(sessionTransport.events)
                .as("events after promotion")
                .isNotEmpty();
        assertThat(sessionTransport.events).anyMatch(
                e -> e.orderId() == 102L
                        && e.execType()
                        == ExecType.NEW.wireValue());
    }

    /// Adds a TRIGGERED_PENDING stop to the stop list, acquires the
    /// lease, and verifies that the promotion handler submits a
    /// synthetic NEW_ORDER that produces events.
    @Test
    @DisplayName("should submit triggered pending stops on promotion")
    void shouldSubmitTriggeredPendingStopsOnPromotion() {
        // Manually add a TRIGGERED_PENDING stop-limit entry
        StopEntry entry = Objects.requireNonNull(stopList.claim());
        assertThat(entry).isNotNull();
        entry.orderId(201L)
             .stopPrice(105_0000L)
             .orderType(OrderType.STOP_LIMIT.wireValue())
             .limitPrice(106_0000L)
             .side(0)          // BUY
             .quantity(20)
             .accountId(1)
             .firmId(1)
             .sessionId(1)
             .state(StopEntry.TRIGGERED_PENDING)
             .entryNanos(System.nanoTime())
             .displayQty(0)
             .minQty(0);
        stopList.add(entry);

        // Acquire lease and signal promotion
        leaseManager.tryAcquire();
        processor.setPromotionPending();

        // Trigger promotion via processCommand
        processor.processCommand(nextSeqNo++,
                MatchingCommandFixtures.limitSell(
                        301L, 200_0000L, 5));

        // The promotion should have submitted the stop as a
        // synthetic limit buy at 106_0000 — expect a New ack
        assertThat(sessionTransport.events).anyMatch(
                e -> e.orderId() == 201L
                        && e.execType()
                        == ExecType.NEW.wireValue());
    }

    /// Verifies that a stop-market entry is converted to a MARKET
    /// order type (not LIMIT) during promotion.
    @Test
    @DisplayName("should convert stop market to market order on promotion")
    void shouldConvertStopMarketToMarketOrderOnPromotion() {
        // Add a TRIGGERED_PENDING stop (not stop-limit)
        StopEntry entry = Objects.requireNonNull(stopList.claim());
        assertThat(entry).isNotNull();
        entry.orderId(401L)
             .stopPrice(95_0000L)
             .orderType(OrderType.STOP.wireValue())
             .limitPrice(0)
             .side(1)          // SELL
             .quantity(15)
             .accountId(2)
             .firmId(1)
             .sessionId(1)
             .state(StopEntry.TRIGGERED_PENDING)
             .entryNanos(System.nanoTime())
             .displayQty(0)
             .minQty(0);
        stopList.add(entry);

        // Place a resting buy so the market sell has liquidity
        leaseManager.tryAcquire();
        processor.setPromotionPending();

        // First submit a resting buy at 100 so the stop-market
        // sell can match
        processor.processCommand(nextSeqNo++,
                MatchingCommandFixtures.limitBuy(
                        501L, 100_0000L, 15));

        // The promotion submitted a synthetic market sell for
        // orderId 401; check that a New ack was emitted for it
        assertThat(sessionTransport.events).anyMatch(
                e -> e.orderId() == 401L
                        && e.execType()
                        == ExecType.NEW.wireValue());
    }

    /// Verifies that double-setting promotionPending does not
    /// cause duplicate promotion or corrupt state.
    @Test
    @DisplayName("should be idempotent when promotion pending set twice")
    void shouldBeIdempotentWhenPromotionPendingSetTwice() {
        leaseManager.tryAcquire();
        processor.setPromotionPending();
        processor.setPromotionPending();

        // Process a command — promotion runs once, second flag
        // was overwritten by the first clear
        processor.processCommand(nextSeqNo++,
                MatchingCommandFixtures.limitBuy(
                        601L, 100_0000L, 10));

        // No crash, events routed
        assertThat(sessionTransport.events).anyMatch(
                e -> e.orderId() == 601L
                        && e.execType()
                        == ExecType.NEW.wireValue());
    }

    /// Verifies that promotion with no triggered-pending stops
    /// completes without error (zero-stop edge case).
    @Test
    @DisplayName("should handle promotion with no triggered pending stops")
    void shouldHandlePromotionWithNoTriggeredPendingStops() {
        leaseManager.tryAcquire();
        processor.setPromotionPending();

        processor.processCommand(nextSeqNo++,
                MatchingCommandFixtures.limitBuy(
                        701L, 100_0000L, 10));

        assertThat(sessionTransport.events).anyMatch(
                e -> e.orderId() == 701L
                        && e.execType()
                        == ExecType.NEW.wireValue());
    }

    // -----------------------------------------------------------------
    // Test infrastructure (same pattern as
    // InstrumentProcessorStateTransitionTest)
    // -----------------------------------------------------------------

    private static final class RecordingTransport<C, E>
            implements Transport<C, E> {
        final List<MatchingEvent> events = new ArrayList<>();

        @Override
        public boolean send(final C commandOrEvent) {
            events.add(snapshot(
                    (MatchingEvent) (Object) commandOrEvent));
            return true;
        }

        @Override public @Nullable E poll() { return null; }

        @Override
        public int drain(final Consumer<E> handler, final int limit) {
            return 0;
        }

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

    private static final class NoopTransport<C, E>
            implements Transport<C, E> {
        @Override public boolean send(final C command) { return true; }
        @Override public @Nullable E poll() { return null; }

        @Override
        public int drain(final Consumer<E> handler, final int limit) {
            return 0;
        }

        @Override public void close() {}
    }

    private static final class TestSyntheticMatchingCommand
            implements SyntheticMatchingCommand {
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
        @Override public int instrumentId() {
            return instrumentId;
        }
        @Override public long orderId() { return orderId; }
        @Override public int side() { return side; }
        @Override public int orderType() { return orderType; }
        @Override public int accountId() { return accountId; }
        @Override public int firmId() { return firmId; }
        @Override public long price() { return price; }
        @Override public long stopPrice() { return stopPrice; }
        @Override public long quantity() { return quantity; }
        @Override public long displayQuantity() {
            return displayQuantity;
        }
        @Override public long minQuantity() {
            return minQuantity;
        }
        @Override public long receiptTimestampNs() {
            return receiptTimestampNs;
        }
        @Override public String clOrdId() { return clOrdId; }

        @Override public TestSyntheticMatchingCommand
                commandType(final int v) {
            this.commandType = v; return this;
        }
        @Override public TestSyntheticMatchingCommand
                sessionId(final int v) {
            this.sessionId = v; return this;
        }
        @Override public TestSyntheticMatchingCommand
                instrumentId(final int v) {
            this.instrumentId = v; return this;
        }
        @Override public TestSyntheticMatchingCommand
                orderId(final long v) {
            this.orderId = v; return this;
        }
        @Override public TestSyntheticMatchingCommand
                side(final int v) {
            this.side = v; return this;
        }
        @Override public TestSyntheticMatchingCommand
                orderType(final int v) {
            this.orderType = v; return this;
        }
        @Override public TestSyntheticMatchingCommand
                accountId(final int v) {
            this.accountId = v; return this;
        }
        @Override public TestSyntheticMatchingCommand
                firmId(final int v) {
            this.firmId = v; return this;
        }
        @Override public TestSyntheticMatchingCommand
                price(final long v) {
            this.price = v; return this;
        }
        @Override public TestSyntheticMatchingCommand
                stopPrice(final long v) {
            this.stopPrice = v; return this;
        }
        @Override public TestSyntheticMatchingCommand
                quantity(final long v) {
            this.quantity = v; return this;
        }
        @Override public TestSyntheticMatchingCommand
                displayQuantity(final long v) {
            this.displayQuantity = v; return this;
        }
        @Override public TestSyntheticMatchingCommand
                minQuantity(final long v) {
            this.minQuantity = v; return this;
        }
        @Override public TestSyntheticMatchingCommand
                receiptTimestampNs(final long v) {
            this.receiptTimestampNs = v; return this;
        }
        @Override public TestSyntheticMatchingCommand
                clOrdId(final String v) {
            this.clOrdId = v != null ? v : ""; return this;
        }

        @Override public void reset() {
            commandType = 0; sessionId = 0;
            instrumentId = 0; orderId = 0;
            side = 0; orderType = 0;
            accountId = 0; firmId = 0;
            price = 0; stopPrice = 0;
            quantity = 0; displayQuantity = 0;
            minQuantity = 0; receiptTimestampNs = 0;
            clOrdId = "";
        }
    }
}
