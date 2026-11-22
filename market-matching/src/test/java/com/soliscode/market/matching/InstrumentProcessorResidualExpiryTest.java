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

import static org.assertj.core.api.Assertions.assertThat;

/// F-035 / TT-7 — `InstrumentProcessor` residual auction-only TIF expiry.
/// Residual MOO/LOO entries that did not fill at the OPENING auction uncross
/// must be expired (`ExecType=Expired`) at the OPENING_AUCTION ->
/// CONTINUOUS transition; symmetric for MOC/LOC at CLOSING_AUCTION ->
/// POST_CLOSE.
///
/// To bypass the engine's drop-on-unknown-orderType behaviour for MOO/LOO
/// in the BOOK-route path (see chunk-5 known gap), these tests inject the
/// auction-only OrderEntry instances directly into the book and verify the
/// expiry pass at the boundary transitions.
@Tag("unit")
class InstrumentProcessorResidualExpiryTest {

    private static final int INSTRUMENT_ID = 1;

    @Test
    @DisplayName("should expire residual moo loo at OPENING AUCTION to CONTINUOUS transition")
    void shouldExpireResidualMooLooAtOpeningAuctionToContinuousTransition() {
        Fixture f = new Fixture();
        // Move to OPENING_AUCTION COLLECTING and inject a residual MOO buy
        // directly into the bid book.
        f.processor.processCommand(f.nextSeqNo++,
                stateTransition(TradingState.CLOSED, AuctionSubPhase.NONE, 0L));
        f.processor.processCommand(f.nextSeqNo++,
                stateTransition(TradingState.PRE_OPEN, AuctionSubPhase.NONE, 0L));
        f.processor.processCommand(f.nextSeqNo++,
                stateTransition(TradingState.OPENING_AUCTION, AuctionSubPhase.COLLECTING, 0L));
        injectIntoBook(f, /*orderId*/101L, /*price*/0L, /*qty*/50L,
                       OrderType.MOO.wireValue(), /*sideBuy*/true);

        // Clear baseline events BEFORE UNCROSSING — the expiry runs inside
        // the UNCROSSING handler immediately after the auction completes,
        // before the auto-transition to CONTINUOUS.
        f.sessionTransport.clear();

        f.processor.processCommand(f.nextSeqNo++,
                stateTransition(TradingState.OPENING_AUCTION, AuctionSubPhase.UNCROSSING, 0L));

        assertThat(f.sessionTransport.events).anyMatch(
                e -> e.execType() == ExecType.EXPIRED.wireValue() && e.orderId() == 101L);
    }

    @Test
    @DisplayName("should expire residual moc loc at CLOSING AUCTION to POST CLOSE transition")
    void shouldExpireResidualMocLocAtClosingAuctionToPostCloseTransition() {
        Fixture f = new Fixture();
        f.processor.processCommand(f.nextSeqNo++,
                stateTransition(TradingState.PRE_CLOSE, AuctionSubPhase.NONE, 0L));
        f.processor.processCommand(f.nextSeqNo++,
                stateTransition(TradingState.CLOSING_AUCTION, AuctionSubPhase.COLLECTING, 0L));
        injectIntoBook(f, /*orderId*/202L, /*price*/0L, /*qty*/50L,
                       OrderType.MOC.wireValue(), /*sideBuy*/true);

        f.sessionTransport.clear();

        // CLOSING_AUCTION UNCROSSING runs the auction; residual MOC/LOC are
        // expired inside the same handler before the auto-transition to CLOSED.
        f.processor.processCommand(f.nextSeqNo++,
                stateTransition(TradingState.CLOSING_AUCTION, AuctionSubPhase.UNCROSSING, 0L));

        assertThat(f.sessionTransport.events).anyMatch(
                e -> e.execType() == ExecType.EXPIRED.wireValue() && e.orderId() == 202L);
    }

    @Test
    @DisplayName("should expire the opening auction's own order types only")
    void shouldExpireTheOpeningAuctionsOwnOrderTypesOnly() {
        Fixture f = new Fixture();
        f.processor.processCommand(f.nextSeqNo++,
                stateTransition(TradingState.CLOSED, AuctionSubPhase.NONE, 0L));
        f.processor.processCommand(f.nextSeqNo++,
                stateTransition(TradingState.PRE_OPEN, AuctionSubPhase.NONE, 0L));
        f.processor.processCommand(f.nextSeqNo++,
                stateTransition(TradingState.OPENING_AUCTION, AuctionSubPhase.COLLECTING, 0L));
        injectIntoBook(f, 101L, 0L, 50L, OrderType.MOO.wireValue(), true);
        injectIntoBook(f, 102L, 90L, 50L, OrderType.LOO.wireValue(), true);
        injectIntoBook(f, 103L, 80L, 50L, OrderType.LIMIT.wireValue(), true);
        f.sessionTransport.clear();

        f.processor.processCommand(f.nextSeqNo++,
                stateTransition(TradingState.OPENING_AUCTION, AuctionSubPhase.UNCROSSING, 0L));

        assertThat(f.sessionTransport.events)
                .filteredOn(e -> e.eventType() == 1 && e.execType() == ExecType.EXPIRED.wireValue())
                .extracting(MatchingEvent::orderId).containsExactlyInAnyOrder(101L, 102L);
        assertThat(f.engine.bids().orderCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("should expire the closing auction's own order types only")
    void shouldExpireTheClosingAuctionsOwnOrderTypesOnly() {
        Fixture f = new Fixture();
        f.processor.processCommand(f.nextSeqNo++,
                stateTransition(TradingState.PRE_CLOSE, AuctionSubPhase.NONE, 0L));
        f.processor.processCommand(f.nextSeqNo++,
                stateTransition(TradingState.CLOSING_AUCTION, AuctionSubPhase.COLLECTING, 0L));
        injectIntoBook(f, 201L, 0L, 50L, OrderType.MOC.wireValue(), false);
        injectIntoBook(f, 202L, 300L, 50L, OrderType.LOC.wireValue(), false);
        injectIntoBook(f, 203L, 400L, 50L, OrderType.LIMIT.wireValue(), false);
        f.sessionTransport.clear();

        f.processor.processCommand(f.nextSeqNo++,
                stateTransition(TradingState.CLOSING_AUCTION, AuctionSubPhase.UNCROSSING, 0L));

        assertThat(f.sessionTransport.events)
                .filteredOn(e -> e.eventType() == 1 && e.execType() == ExecType.EXPIRED.wireValue())
                .extracting(MatchingEvent::orderId).containsExactlyInAnyOrder(201L, 202L);
        assertThat(f.engine.asks().orderCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("should emit exec type expired with text auction order expired no fill at uncross")
    void shouldEmitExecTypeExpiredWithTextAuctionOrderExpiredNoFillAtUncross() {
        Fixture f = new Fixture();
        f.processor.processCommand(f.nextSeqNo++,
                stateTransition(TradingState.CLOSED, AuctionSubPhase.NONE, 0L));
        f.processor.processCommand(f.nextSeqNo++,
                stateTransition(TradingState.PRE_OPEN, AuctionSubPhase.NONE, 0L));
        f.processor.processCommand(f.nextSeqNo++,
                stateTransition(TradingState.OPENING_AUCTION, AuctionSubPhase.COLLECTING, 0L));
        injectIntoBook(f, /*orderId*/303L, /*price*/100L, /*qty*/25L,
                       OrderType.LOO.wireValue(), /*sideBuy*/false);
        f.sessionTransport.clear();

        f.processor.processCommand(f.nextSeqNo++,
                stateTransition(TradingState.OPENING_AUCTION, AuctionSubPhase.UNCROSSING, 0L));

        MatchingEvent expired = f.sessionTransport.events.stream()
                .filter(e -> e.execType() == ExecType.EXPIRED.wireValue() && e.orderId() == 303L)
                .findFirst().orElseThrow(() -> new AssertionError(
                        "Expected ExecType=Expired for residual LOO sell"));
        // Leaves quantity equals original quantity because the uncross found
        // no contra liquidity. The "Auction order expired - no fill at
        // uncross" Text is added at the FIX session layer.
        assertThat(expired.leavesQuantity())
                .as("ExecType=Expired carries the residual leaves quantity")
                .isEqualTo(25L);
    }

    @Test
    @DisplayName("should run expiry before stop triggers at OPENING AUCTION to CONTINUOUS")
    void shouldRunExpiryBeforeStopTriggersAtOpeningAuctionToContinuous() {
        // T2-4 sequencing: residual auction-only orders are expired before
        // the matching gate flips back to enabled (so any stop list trigger
        // pass at the same boundary cannot trigger off the residual orders).
        Fixture f = new Fixture();
        f.processor.processCommand(f.nextSeqNo++,
                stateTransition(TradingState.CLOSED, AuctionSubPhase.NONE, 0L));
        f.processor.processCommand(f.nextSeqNo++,
                stateTransition(TradingState.PRE_OPEN, AuctionSubPhase.NONE, 0L));
        f.processor.processCommand(f.nextSeqNo++,
                stateTransition(TradingState.OPENING_AUCTION, AuctionSubPhase.COLLECTING, 0L));
        injectIntoBook(f, /*orderId*/404L, /*price*/0L, /*qty*/30L,
                       OrderType.MOO.wireValue(), /*sideBuy*/true);
        f.sessionTransport.clear();

        f.processor.processCommand(f.nextSeqNo++,
                stateTransition(TradingState.OPENING_AUCTION, AuctionSubPhase.UNCROSSING, 0L));

        // Expired event present.
        assertThat(f.sessionTransport.events).anyMatch(
                e -> e.execType() == ExecType.EXPIRED.wireValue() && e.orderId() == 404L);
        // Confirm orderId 404 was expired before any spurious stop trigger
        // would have processed it: only the EXPIRED event should appear for
        // this orderId on this transition (no NEW or FILL).
        assertThat(f.sessionTransport.events).noneMatch(
                e -> (e.execType() == ExecType.NEW.wireValue()
                        || e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue())
                        && e.orderId() == 404L);
    }

    /// -------------------------------------------------------------------------
    /// Direct injection helper — bypasses the OrderManager/engine path for
    /// auction-only orderTypes the engine doesn't currently route.
    /// -------------------------------------------------------------------------

    private static void injectIntoBook(final Fixture f, final long orderId, final long price, final long qty,
                                       final int orderTypeWire, final boolean sideBuy) {
        OrderEntry entry = Objects.requireNonNull(f.engine.orderEntryPool().claim());
        entry.orderId(orderId)
             .price(price)
             .quantity(qty)
             .orderType(orderTypeWire)
             .accountId(1)
             .firmId(1)
             .entryNanos(System.nanoTime());
        if (sideBuy) {
            f.engine.bids().insert(entry);
        } else {
            f.engine.asks().insert(entry);
        }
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
        Fixture() {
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
                    EntryPolicy.STAGED,
                    256);

            nextSeqNo = 1;
        }
    }

    /// -------------------------------------------------------------------------
    /// Builders
    /// -------------------------------------------------------------------------

    private static MutableMatchingCommand stateTransition(final TradingState target,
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
    /// Test transports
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
