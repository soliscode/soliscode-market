/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.Arrays;
import java.util.Set;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.NonContPhaseAction;
import com.soliscode.market.api.OffsetMode;
import com.soliscode.market.api.PegConfig;
import com.soliscode.market.api.PegType;
import com.soliscode.market.api.PostCloseMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.UnavailableRefAction;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0065 — Integration tests for `LAST_PEG` reprice passes.
///
/// A LAST-pegged order's effective price is `lastTradePrice + pegOffset`;
/// the order is repriced on every print rather than on BBO change. These
/// tests submit a LAST-peg order before any trade has occurred (so it
/// goes dormant for lack of a reference), trigger a fill, and assert the
/// peg is woken up and rested at `tradePrice + offset`.
@Tag("unit")
class LastPegRepricePassTest {

    private static final int INSTRUMENT_ID = 1;

    /// Tick size of 1 (raw integers; no decimal scaling in tests).
    private static final long TICK_SIZE = 1L;

    private InstrumentStateStore stateStore;
    private OrderManager orderManager;
    private ClobMatchingEngine engine;
    private InstrumentProcessor processor;
    private long nextSeqNo;

    @BeforeEach
    @SuppressWarnings("NullAway")
    void setUp() {
        stateStore = new InstrumentStateStore(INSTRUMENT_ID, TradingState.CONTINUOUS);

        OrderStatePool statePool = new OrderStatePool(256);
        StopEntryPool stopEntryPool = new StopEntryPool(32);
        @SuppressWarnings("unchecked")
        ArrayDequePool<StopEntry> stopDequePool = new ArrayDequePool<>(32, 4);
        StopList stopList = new StopList(16, 64, stopEntryPool, stopDequePool, 4);

        orderManager = new OrderManager(256, statePool, stopList);
        engine = EngineFixtures.defaultEngine();

        BookChangedBufferPool bookChangedPool = new BookChangedBufferPool(8, 5);
        ClosingPriceStore closingPriceStore = new ClosingPriceStore(4);
        AuctionManager auctionManager = new AuctionManager(
                MaxVolumeAuctionStrategy.INSTANCE, closingPriceStore, INSTRUMENT_ID);
        PostCloseManager postCloseManager = new PostCloseManager(
                PostCloseMode.NO_ENTRY, closingPriceStore);

        @SuppressWarnings("unchecked")
        Transport<MatchingCommand, MatchingEvent>[] sessionTransports = new Transport[4];
        Arrays.fill(sessionTransports, new NoopTransport<>());

        Transport<MatchingCommand, MatchingEvent> inboundStub = new NoopTransport<>();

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
                null,
                null,
                new TestSyntheticMatchingCommand(),
                null,
                null);

        PegConfig cfg = new PegConfig(
                true,
                Set.of(
                        PegType.BID_PEG.wireValue(),
                        PegType.ASK_PEG.wireValue(),
                        PegType.MID_PEG.wireValue(),
                        PegType.MARKET_PEG.wireValue(),
                        PegType.LAST_PEG.wireValue()),
                OffsetMode.NO_OFFSET,
                UnavailableRefAction.ACCEPT_AND_HOLD,
                NonContPhaseAction.HOLD_DORMANT,
                8);

        int orderCapacity = 64;
        DormantEntryPool dormantEntryPool = new DormantEntryPool(orderCapacity);
        DormantPegList dormantPegList = new DormantPegList(orderCapacity, dormantEntryPool);

        processor.initPegSupport(cfg, dormantPegList, orderCapacity, TICK_SIZE);

        nextSeqNo = 1;
    }

    /// AC-LAST-01 — A LAST-pegged buy with offset 0 dormants when there
    /// is no last-trade reference yet, then prices at the trade price
    /// once a fill prints.
    @Test
    @DisplayName("last peg dormants before first trade then prices at last trade")
    void lastPegDormantsBeforeFirstTradeThenPricesAtLastTrade() {
        // Submit LAST-peg buy first, before any trade has occurred.
        // Reference unavailable → goes dormant (ACCEPT_AND_HOLD).
        processor.processCommand(nextSeqNo++, pegBuy(1L, PegType.LAST_PEG, 50L, 0, 5L));

        OrderState before = orderManager.getState(1L);
        assertThat(before).isNotNull();
        assertThat(before.isDormant()).as("LAST-peg dormant before first trade").isTrue();

        // Two orders cross → a trade prints at 100.
        processor.processCommand(nextSeqNo++, limitSell(10L, 100L, 5L));
        processor.processCommand(nextSeqNo++, limitBuy(11L, 100L, 5L));
        assertThat(engine.lastTradePx()).isEqualTo(100L);

        // The LAST-peg should now be live in the book at price=100.
        OrderState after = orderManager.getState(1L);
        assertThat(after).isNotNull();
        assertThat(after.isDormant()).as("activated after first trade").isFalse();
        assertThat(after.price()).isEqualTo(100L);
    }

    /// AC-LAST-02 — Positive peg offset adds ticks to the last-trade price.
    @Test
    @DisplayName("last peg positive offset adds ticks")
    void lastPegPositiveOffsetAddsTicks() {
        processor.processCommand(nextSeqNo++, pegBuy(1L, PegType.LAST_PEG, 50L, +3, 5L));

        // Trigger a trade at 100.
        processor.processCommand(nextSeqNo++, limitSell(10L, 100L, 5L));
        processor.processCommand(nextSeqNo++, limitBuy(11L, 100L, 5L));

        OrderState after = orderManager.getState(1L);
        assertThat(after).isNotNull();
        assertThat(after.price()).isEqualTo(100L + 3 * TICK_SIZE);
    }

    /// AC-LAST-03 — A subsequent trade at a new price reprices the
    /// resting LAST-peg.
    @Test
    @DisplayName("last peg reprices on subsequent trade")
    void lastPegRepricesOnSubsequentTrade() {
        processor.processCommand(nextSeqNo++, pegBuy(1L, PegType.LAST_PEG, 50L, 0, 5L));

        // First trade at 100.
        processor.processCommand(nextSeqNo++, limitSell(10L, 100L, 5L));
        processor.processCommand(nextSeqNo++, limitBuy(11L, 100L, 5L));
        assertThat(orderManager.getState(1L).price()).isEqualTo(100L);

        // Second trade at 120.
        processor.processCommand(nextSeqNo++, limitSell(20L, 120L, 5L));
        processor.processCommand(nextSeqNo++, limitBuy(21L, 120L, 5L));

        assertThat(engine.lastTradePx()).isEqualTo(120L);
        assertThat(orderManager.getState(1L).price()).isEqualTo(120L);
    }

    /// AC-LAST-04 — Cancel of a LAST-peg removes it from both the peg
    /// index and the book/dormant list.
    @Test
    @DisplayName("last peg cancel removes from book and index")
    void lastPegCancelRemovesFromBookAndIndex() {
        // Establish a last-trade reference first.
        processor.processCommand(nextSeqNo++, limitSell(10L, 100L, 5L));
        processor.processCommand(nextSeqNo++, limitBuy(11L, 100L, 5L));
        assertThat(engine.lastTradePx()).isEqualTo(100L);

        // Place a LAST-peg buy at the current last-trade price.
        processor.processCommand(nextSeqNo++, pegBuy(1L, PegType.LAST_PEG, 50L, 0, 5L));
        assertThat(orderManager.getState(1L)).isNotNull();
        assertThat(orderManager.getState(1L).price()).isEqualTo(100L);

        // Cancel.
        processor.processCommand(nextSeqNo++, cancel(1L));
        assertThat(orderManager.getState(1L)).isNull();
    }

    // ---- helpers ----

    private static MutableMatchingCommand limitBuy(final long orderId, final long price, final long qty) {
        return new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(INSTRUMENT_ID)
                .orderId(orderId).side(0).orderType(0)
                .price(price).quantity(qty).accountId(1).firmId(1);
    }

    private static MutableMatchingCommand limitSell(final long orderId, final long price, final long qty) {
        return new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(INSTRUMENT_ID)
                .orderId(orderId).side(1).orderType(0)
                .price(price).quantity(qty).accountId(2).firmId(1);
    }

    private static MutableMatchingCommand pegBuy(final long orderId, final PegType pegType,
                                                  final long price, final int pegOffset, final long qty) {
        return new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(INSTRUMENT_ID)
                .orderId(orderId).side(0).orderType(0)
                .price(price).quantity(qty).accountId(1).firmId(1)
                .pegType(pegType.wireValue()).pegOffset(pegOffset);
    }

    private static MutableMatchingCommand cancel(final long orderId) {
        return new MutableMatchingCommand()
                .commandType(2).sessionId(1).instrumentId(INSTRUMENT_ID)
                .orderId(orderId);
    }

    // ---- test infrastructure ----

    private static final class NoopTransport<C, E> implements Transport<C, E> {
        @Override public boolean send(final C v) { return true; }
        @Override public @Nullable E poll() { return null; }
        @Override public int drain(final Consumer<E> h, final int limit) { return 0; }
        @Override public void close() {}
    }

    private static final class TestSyntheticMatchingCommand implements SyntheticMatchingCommand {
        private int commandType, sessionId, instrumentId, side, orderType, accountId, firmId;
        private long orderId, price, stopPrice, quantity, displayQuantity, minQuantity, receiptTimestampNs;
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

        @Override public TestSyntheticMatchingCommand commandType(final int v) { commandType = v; return this; }
        @Override public TestSyntheticMatchingCommand sessionId(final int v) { sessionId = v; return this; }
        @Override public TestSyntheticMatchingCommand instrumentId(final int v) { instrumentId = v; return this; }
        @Override public TestSyntheticMatchingCommand orderId(final long v) { orderId = v; return this; }
        @Override public TestSyntheticMatchingCommand side(final int v) { side = v; return this; }
        @Override public TestSyntheticMatchingCommand orderType(final int v) { orderType = v; return this; }
        @Override public TestSyntheticMatchingCommand accountId(final int v) { accountId = v; return this; }
        @Override public TestSyntheticMatchingCommand firmId(final int v) { firmId = v; return this; }
        @Override public TestSyntheticMatchingCommand price(final long v) { price = v; return this; }
        @Override public TestSyntheticMatchingCommand stopPrice(final long v) { stopPrice = v; return this; }
        @Override public TestSyntheticMatchingCommand quantity(final long v) { quantity = v; return this; }
        @Override public TestSyntheticMatchingCommand displayQuantity(final long v) {
            displayQuantity = v; return this;
        }
        @Override public TestSyntheticMatchingCommand minQuantity(final long v) { minQuantity = v; return this; }
        @Override public TestSyntheticMatchingCommand receiptTimestampNs(final long v) {
            receiptTimestampNs = v; return this;
        }
        @Override public TestSyntheticMatchingCommand clOrdId(final String v) {
            clOrdId = v != null ? v : ""; return this;
        }

        @Override public void reset() {
            commandType = 0; sessionId = 0; instrumentId = 0; orderId = 0;
            side = 0; orderType = 0; accountId = 0; firmId = 0;
            price = 0; stopPrice = 0; quantity = 0; displayQuantity = 0;
            minQuantity = 0; receiptTimestampNs = 0; clOrdId = "";
        }
    }
}
