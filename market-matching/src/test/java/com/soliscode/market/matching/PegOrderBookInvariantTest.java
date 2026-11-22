/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BookChanged;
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

/// Property-based / fuzz test for Feature 025 peg orders.
///
/// Verifies that the order book is never crossed (bestBid > bestAsk) after any
/// arbitrary sequence of new limit orders, new peg orders, and cancels. Uses a
/// fixed-seed RNG for reproducibility.
///
/// Invariant: after every operation,
///   `bestBid == Long.MIN_VALUE || bestAsk == Long.MIN_VALUE || bestBid <= bestAsk`
///
/// Prices are in [LOW_PRICE, HIGH_PRICE]. Buyers use account 1, sellers use
/// account 2 so SMP never fires (distinct accounts), keeping the focus on
/// cascade correctness.
@Tag("unit")
class PegOrderBookInvariantTest {

    private static final int  INSTRUMENT_ID = 1;
    private static final long TICK_SIZE     = 1L;
    private static final long LOW_PRICE     = 80L;
    private static final long HIGH_PRICE    = 120L;
    private static final long QTY          = 5L;
    private static final int  ACCOUNT_BUY  = 1;
    private static final int  ACCOUNT_SELL = 2;
    private static final int  FIRM_ID      = 1;

    private static final PegType[] PEG_TYPES = {
        PegType.BID_PEG, PegType.ASK_PEG, PegType.MID_PEG, PegType.MARKET_PEG
    };

    private ClobMatchingEngine engine;
    private InstrumentProcessor processor;
    private long seqNo = 1L;

    @BeforeEach
    @SuppressWarnings("NullAway")
    void setUp() {
        OrderStatePool statePool = new OrderStatePool(512);
        StopEntryPool stopEntryPool = new StopEntryPool(64);
        @SuppressWarnings("unchecked")
        ArrayDequePool<StopEntry> stopDequePool = new ArrayDequePool<>(64, 4);
        StopList stopList = new StopList(32, 128, stopEntryPool, stopDequePool, 8);

        OrderManager orderManager = new OrderManager(512, statePool, stopList);
        engine = EngineFixtures.defaultEngine();

        InstrumentStateStore stateStore = new InstrumentStateStore(INSTRUMENT_ID, TradingState.CONTINUOUS);
        BookChangedBufferPool bookChangedPool = new BookChangedBufferPool(8, 5);
        ClosingPriceStore closingPriceStore = new ClosingPriceStore(4);
        AuctionManager auctionManager = new AuctionManager(
                MaxVolumeAuctionStrategy.INSTANCE, closingPriceStore, INSTRUMENT_ID);
        PostCloseManager postCloseManager = new PostCloseManager(
                PostCloseMode.NO_ENTRY, closingPriceStore);

        @SuppressWarnings("unchecked")
        Transport<MatchingCommand, MatchingEvent>[] sessionTransports = new Transport[4];
        Arrays.fill(sessionTransports, new NoopTransport<>());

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
                new NoopTransport<>(),
                sessionTransports,
                (Transport<?, BookChanged>) null,
                null,
                new StubSyntheticCommand(),
                null,
                null);

        PegConfig cfg = new PegConfig(
                true,
                Set.of(
                        PegType.BID_PEG.wireValue(),
                        PegType.ASK_PEG.wireValue(),
                        PegType.MID_PEG.wireValue(),
                        PegType.MARKET_PEG.wireValue()),
                OffsetMode.NO_OFFSET,
                UnavailableRefAction.ACCEPT_AND_HOLD,
                NonContPhaseAction.HOLD_DORMANT,
                8);

        int orderCapacity = 512;
        DormantEntryPool dormantPool = new DormantEntryPool(orderCapacity);
        DormantPegList dormantList = new DormantPegList(orderCapacity, dormantPool);
        processor.initPegSupport(cfg, dormantList, orderCapacity, TICK_SIZE);
    }

    @Test
    @DisplayName("order book is never crossed after arbitrary peg and limit sequences")
    void orderBookIsNeverCrossedAfterArbitraryPegAndLimitSequences() {
        Random rng = new Random(0xDEADBEEFL);
        List<Long> submittedIds = new ArrayList<>();
        long nextOrderId = 1L;

        for (int iter = 0; iter < 500; iter++) {
            int action = rng.nextInt(4);
            switch (action) {
                case 0 -> {
                    // New limit buy
                    long id = nextOrderId++;
                    long price = LOW_PRICE + rng.nextInt((int) (HIGH_PRICE - LOW_PRICE + 1));
                    processor.processCommand(seqNo++, limitBuy(id, price, QTY));
                    submittedIds.add(id);
                }
                case 1 -> {
                    // New limit sell
                    long id = nextOrderId++;
                    long price = LOW_PRICE + rng.nextInt((int) (HIGH_PRICE - LOW_PRICE + 1));
                    processor.processCommand(seqNo++, limitSell(id, price, QTY));
                    submittedIds.add(id);
                }
                case 2 -> {
                    // New peg order
                    long id = nextOrderId++;
                    PegType type = PEG_TYPES[rng.nextInt(PEG_TYPES.length)];
                    long price = LOW_PRICE + rng.nextInt((int) (HIGH_PRICE - LOW_PRICE + 1));
                    int side = switch (type) {
                        case BID_PEG    -> 0;  // buy pegs to best bid
                        case ASK_PEG    -> 1;  // sell pegs to best ask
                        default         -> rng.nextInt(2);  // MID/MARKET: random side
                    };
                    processor.processCommand(seqNo++, pegOrder(id, side, price, type));
                    submittedIds.add(id);
                }
                case 3 -> {
                    // Cancel a randomly chosen previously submitted order
                    if (!submittedIds.isEmpty()) {
                        int idx = rng.nextInt(submittedIds.size());
                        long id = submittedIds.remove(idx);
                        processor.processCommand(seqNo++, cancel(id));
                    }
                }
                default -> throw new AssertionError("unreachable");
            }

            // Invariant: book must not be crossed after every operation
            long bestBid = engine.bids().bestPrice();
            long bestAsk = engine.asks().bestPrice();
            boolean hasBid = (bestBid != Long.MIN_VALUE);
            boolean hasAsk = (bestAsk != Long.MIN_VALUE);
            if (hasBid && hasAsk) {
                assertThat(bestBid)
                        .as("book crossed at iteration %d: bestBid=%d > bestAsk=%d",
                                iter, bestBid, bestAsk)
                        .isLessThanOrEqualTo(bestAsk);
            }
        }
    }

    // -------------------------------------------------------------------------
    // Command factories
    // -------------------------------------------------------------------------

    private static MutableMatchingCommand limitBuy(final long orderId, final long price, final long qty) {
        return new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(INSTRUMENT_ID)
                .orderId(orderId).side(0).orderType(0)
                .price(price).quantity(qty).accountId(ACCOUNT_BUY).firmId(FIRM_ID);
    }

    private static MutableMatchingCommand limitSell(final long orderId, final long price, final long qty) {
        return new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(INSTRUMENT_ID)
                .orderId(orderId).side(1).orderType(0)
                .price(price).quantity(qty).accountId(ACCOUNT_SELL).firmId(FIRM_ID);
    }

    private static MutableMatchingCommand pegOrder(final long orderId, final int side,
                                                    final long price, final PegType pegType) {
        int accountId = (side == 0) ? ACCOUNT_BUY : ACCOUNT_SELL;
        return new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(INSTRUMENT_ID)
                .orderId(orderId).side(side).orderType(0)
                .price(price).quantity(QTY)
                .accountId(accountId).firmId(FIRM_ID)
                .pegType(pegType.wireValue()).pegOffset(0);
    }

    private static MutableMatchingCommand cancel(final long orderId) {
        return new MutableMatchingCommand()
                .commandType(2).sessionId(1).instrumentId(INSTRUMENT_ID)
                .orderId(orderId).accountId(ACCOUNT_BUY).firmId(FIRM_ID);
    }

    // -------------------------------------------------------------------------
    // Infrastructure stubs
    // -------------------------------------------------------------------------

    private static final class NoopTransport<C, E> implements Transport<C, E> {
        @Override public boolean send(final C v) { return true; }
        @Override public @Nullable E poll() { return null; }
        @Override public int drain(final Consumer<E> h, final int limit) { return 0; }
        @Override public void close() {}
    }

    private static final class StubSyntheticCommand implements SyntheticMatchingCommand {
        private int commandType, sessionId, instrumentId, side, orderType, accountId, firmId;
        private long orderId, price, stopPrice, quantity, displayQuantity, minQuantity,
                receiptTimestampNs;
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

        @Override public StubSyntheticCommand commandType(final int v) { commandType = v; return this; }
        @Override public StubSyntheticCommand sessionId(final int v) { sessionId = v; return this; }
        @Override public StubSyntheticCommand instrumentId(final int v) { instrumentId = v; return this; }
        @Override public StubSyntheticCommand orderId(final long v) { orderId = v; return this; }
        @Override public StubSyntheticCommand side(final int v) { side = v; return this; }
        @Override public StubSyntheticCommand orderType(final int v) { orderType = v; return this; }
        @Override public StubSyntheticCommand accountId(final int v) { accountId = v; return this; }
        @Override public StubSyntheticCommand firmId(final int v) { firmId = v; return this; }
        @Override public StubSyntheticCommand price(final long v) { price = v; return this; }
        @Override public StubSyntheticCommand stopPrice(final long v) { stopPrice = v; return this; }
        @Override public StubSyntheticCommand quantity(final long v) { quantity = v; return this; }
        @Override public StubSyntheticCommand displayQuantity(final long v) { displayQuantity = v; return this; }
        @Override public StubSyntheticCommand minQuantity(final long v) { minQuantity = v; return this; }
        @Override public StubSyntheticCommand receiptTimestampNs(final long v) {
            receiptTimestampNs = v; return this;
        }
        @Override public StubSyntheticCommand clOrdId(final String v) {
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
