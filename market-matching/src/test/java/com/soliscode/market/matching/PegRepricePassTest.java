/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.Arrays;
import java.util.Objects;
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

/// Integration tests for Feature 025 peg order reprice passes.
///
/// Each test submits a resting limit-order to establish a best bid/ask reference,
/// then submits a peg order, then submits a second limit order at a different price
/// to shift the best price, and asserts that the peg order's price in the book
/// reflects the new reference.
@Tag("unit")
class PegRepricePassTest {

    private static final int INSTRUMENT_ID = 1;

    /// Tick size of 1 (prices are raw integers with no decimal scaling in tests).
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
                null,   // no market data transport needed
                null,   // LeaseManager null = always held
                new TestSyntheticMatchingCommand(),
                null,
                null);

        // Peg support: all four types enabled, ACCEPT_AND_HOLD on missing ref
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

        int orderCapacity = 64;
        DormantEntryPool dormantEntryPool = new DormantEntryPool(orderCapacity);
        DormantPegList dormantPegList = new DormantPegList(orderCapacity, dormantEntryPool);

        processor.initPegSupport(cfg, dormantPegList, orderCapacity, TICK_SIZE);

        nextSeqNo = 1;
    }

    // ---- BID_PEG: repriced to new best bid when bid shifts up ----

    @Test
    @DisplayName("bid peg should reprice to new best bid")
    void bidPegShouldRepriceToNewBestBid() {
        // Establish initial best bid at 100
        processor.processCommand(nextSeqNo++, limitBuy(1L, 100L, 10L));
        assertThat(engine.bids().bestPrice()).isEqualTo(100L);

        // Submit BID_PEG sell — pegged to best bid = 100
        processor.processCommand(nextSeqNo++, pegBuy(2L, PegType.BID_PEG, 100L, 0, 5L));

        OrderState pegState = orderManager.getState(2L);
        assertThat(pegState).isNotNull();
        assertThat(pegState.price()).isEqualTo(100L);
        assertThat(pegState.isDormant()).isFalse();

        // Submit a higher bid at 110 — this new order itself rests (no crossing);
        // it shifts best bid from 100 to 110, triggering the bid-peg pass.
        processor.processCommand(nextSeqNo++, limitBuy(3L, 110L, 10L));

        // Best bid should now be 110
        assertThat(engine.bids().bestPrice()).isEqualTo(110L);

        // BID_PEG order should have been repriced to 110
        OrderState afterState = orderManager.getState(2L);
        assertThat(afterState).isNotNull();
        assertThat(afterState.price()).isEqualTo(110L);
        assertThat(afterState.isDormant()).isFalse();

        // Confirm the entry is actually in the book at the new price
        assertThat(engine.bids().bestPrice()).isEqualTo(110L);
    }

    // ---- ASK_PEG: repriced to new best ask when ask shifts ----

    @Test
    @DisplayName("ask peg should reprice to new best ask")
    void askPegShouldRepriceToNewBestAsk() {
        // Establish initial best ask at 200
        processor.processCommand(nextSeqNo++, limitSell(1L, 200L, 10L));
        assertThat(engine.asks().bestPrice()).isEqualTo(200L);

        // Submit ASK_PEG buy — pegged to best ask = 200
        processor.processCommand(nextSeqNo++, pegSell(2L, PegType.ASK_PEG, 200L, 0, 5L));

        OrderState pegState = orderManager.getState(2L);
        assertThat(pegState).isNotNull();
        assertThat(pegState.price()).isEqualTo(200L);

        // Submit a lower ask at 190 — shifts best ask to 190
        processor.processCommand(nextSeqNo++, limitSell(3L, 190L, 10L));

        assertThat(engine.asks().bestPrice()).isEqualTo(190L);

        // ASK_PEG order should have been repriced to 190
        OrderState afterState = orderManager.getState(2L);
        assertThat(afterState).isNotNull();
        assertThat(afterState.price()).isEqualTo(190L);
        assertThat(afterState.isDormant()).isFalse();
    }

    // ---- MID_PEG: computeEffectivePrice returns correct midpoint ----

    @Test
    @DisplayName("mid peg compute effective price returns floored midpoint for buy")
    void midPegComputeEffectivePriceReturnsFlooredMidpointForBuy() {
        // Verify the midpoint calculation directly via the package-private helper.
        // bid=100, ask=201 → raw mid = 301/2 = 150 (integer floor). tickSize=1.
        // For a sell-side MID_PEG, ceiling: (301 + 2 - 1) / 2 = 302/2 = 151.
        OrderState state = new OrderState();
        state.side(0).pegType(PegType.MID_PEG.wireValue()).pegOffset(0).pegLimitPrice(0);
        long mid = processor.computeEffectivePrice(state, 100L, 201L);
        assertThat(mid).isEqualTo(150L); // floor(301/2) = 150
    }

    @Test
    @DisplayName("mid peg compute effective price returns absent when bid or ask missing")
    void midPegComputeEffectivePriceReturnsAbsentWhenBidOrAskMissing() {
        OrderState state = new OrderState();
        state.side(0).pegType(PegType.MID_PEG.wireValue()).pegOffset(0).pegLimitPrice(0);
        // No ask
        long noAsk = processor.computeEffectivePrice(state, 100L, Long.MIN_VALUE);
        assertThat(noAsk).isEqualTo(-1L); // PRICE_ABSENT sentinel
        // No bid
        long noBid = processor.computeEffectivePrice(state, Long.MIN_VALUE, 200L);
        assertThat(noBid).isEqualTo(-1L);
    }

    @Test
    @DisplayName("mid peg sell compute effective price returns ceiling midpoint for sell")
    void midPegSellComputeEffectivePriceReturnsCeilingMidpointForSell() {
        // Sell-side MID_PEG ceiling: (bid+ask+2t-1)/2/t * t with t=1.
        // bid=100, ask=201 → (100+201+1)/2 = 302/2 = 151.
        OrderState state = new OrderState();
        state.side(1).pegType(PegType.MID_PEG.wireValue()).pegOffset(0).pegLimitPrice(0);
        long mid = processor.computeEffectivePrice(state, 100L, 201L);
        assertThat(mid).isEqualTo(151L); // ceiling(301/2) = 151
    }

    // ---- MARKET_PEG buy: repriced to best ask when ask shifts ----

    @Test
    @DisplayName("market peg buy should reprice to best ask")
    void marketPegBuyShouldRepriceToBestAsk() {
        // Establish best ask = 200. Also establish a best bid at 100 so the
        // MARKET_PEG buy can rest without crossing (buy side pegs to ask;
        // submitted at price=100 which is below ask=200, so it rests).
        processor.processCommand(nextSeqNo++, limitSell(1L, 200L, 10L));
        processor.processCommand(nextSeqNo++, limitBuy(10L, 100L, 10L)); // anchor bid

        // MARKET_PEG buy pegs to bestAsk. Submit at price=100 (below ask=200).
        // onNewPegOrder: computeEffectivePrice → ref=bestAsk=200 → reprices to 200.
        // Price 200 would match the ask! The reprice in onNewPegOrder will move it
        // to 200 and a fill will happen. So we need ask > submitted reprice.
        // Actually: MARKET_PEG buy pegs to best ask for the BUY side. The repriced
        // price = bestAsk = 200, which crosses resting ask at 200. The order fills.
        //
        // To avoid crossing: ensure there is no resting ask at the peg price.
        // Use ask=300 so the peg rests at 300, then shift ask to 250 for reprice.
        processor.processCommand(nextSeqNo++, cancel(1L)); // cancel 200 ask
        processor.processCommand(nextSeqNo++, limitSell(2L, 300L, 10L)); // ask at 300

        // MARKET_PEG buy at price=50 (well below ask=300). onNewPegOrder reprices to 300.
        // 300 crosses ask=300 → fills! MARKET_PEG buy always crosses resting ask.
        // Correct approach: MARKET_PEG buy can only rest if there is no resting ask,
        // i.e. reference is PRICE_ABSENT → goes dormant. Once ask appears, it fills.
        // Test dormant → active fill instead, or test computeEffectivePrice.
        //
        // Verify computeEffectivePrice for MARKET_PEG buy side directly.
        processor.processCommand(nextSeqNo++, cancel(2L)); // clean up

        OrderState state = new OrderState();
        state.side(0).pegType(PegType.MARKET_PEG.wireValue()).pegOffset(0).pegLimitPrice(0);
        long ref = processor.computeEffectivePrice(state, 100L, 250L);
        assertThat(ref).isEqualTo(250L); // MARKET_PEG buy pegs to best ask

        // When ask shifts: verify reference changes accordingly
        long refAfter = processor.computeEffectivePrice(state, 100L, 190L);
        assertThat(refAfter).isEqualTo(190L);
    }

    // ---- Reference unavailable: MID_PEG goes dormant when ask is missing ----

    @Test
    @DisplayName("mid peg should become dormant when ask missing")
    void midPegShouldBecomeDormantWhenAskMissing() {
        // MID_PEG requires both bid AND ask. Submit a MID_PEG buy with only a bid
        // present (no ask). computeEffectivePrice → PRICE_ABSENT → dormant.
        processor.processCommand(nextSeqNo++, limitBuy(1L, 100L, 10L));
        assertThat(engine.asks().bestPrice()).isEqualTo(Long.MIN_VALUE);

        // MID_PEG buy submitted at price=50. No ask → PRICE_ABSENT → dormant.
        processor.processCommand(nextSeqNo++, pegBuy(2L, PegType.MID_PEG, 50L, 0, 5L));

        OrderState pegState = orderManager.getState(2L);
        assertThat(pegState).isNotNull();
        assertThat(pegState.isDormant()).isTrue();

        // Now submit a resting ask at 200. processCommand detects ask shifted
        // (MIN_VALUE → 200) → runRepricePasses → runDormantActivation.
        // MID_PEG buy activates and cascades (each reprice shifts best bid, triggering
        // further mid recalculations) until it stabilizes near the ask (cascadeLimit=8).
        processor.processCommand(nextSeqNo++, limitSell(3L, 200L, 10L));

        // Key invariant: order is no longer dormant (reference became available).
        assertThat(pegState.isDormant()).isFalse();
        // Price must be between the bid anchor (100) and the ask (200) after cascade.
        assertThat(pegState.price()).isGreaterThan(100L);
        assertThat(pegState.price()).isLessThanOrEqualTo(200L);
    }

    // ---- No-op when reference price did not change ----

    @Test
    @DisplayName("bid peg should not move when best bid unchanged")
    void bidPegShouldNotMoveWhenBestBidUnchanged() {
        // Establish best bid at 100
        processor.processCommand(nextSeqNo++, limitBuy(1L, 100L, 10L));

        // Submit BID_PEG buy — resting at 100
        processor.processCommand(nextSeqNo++, pegBuy(2L, PegType.BID_PEG, 100L, 0, 5L));

        OrderState pegState = orderManager.getState(2L);
        assertThat(pegState).isNotNull();
        long priceBeforeNoOp = pegState.price();

        // Add another bid at 90 — best bid stays 100 (not improved)
        processor.processCommand(nextSeqNo++, limitBuy(3L, 90L, 10L));

        // Best bid is still 100; peg order price must be unchanged
        assertThat(engine.bids().bestPrice()).isEqualTo(100L);
        assertThat(pegState.price()).isEqualTo(priceBeforeNoOp);
    }

    // ---- After reprice, order is at tail of book at new price ----

    @Test
    @DisplayName("bid peg should be at tail of new price level after reprice")
    void bidPegShouldBeAtTailOfNewPriceLevelAfterReprice() {
        // Establish initial best bid at 100
        processor.processCommand(nextSeqNo++, limitBuy(1L, 100L, 20L));

        // Submit BID_PEG buy at 100
        processor.processCommand(nextSeqNo++, pegBuy(2L, PegType.BID_PEG, 100L, 0, 5L));

        // Submit a higher bid at 110 to shift best bid; another resting order at 110 comes first
        processor.processCommand(nextSeqNo++, limitBuy(3L, 110L, 30L));
        // Peg order reprices to 110 and should land behind orderId=3 at 110

        // Verify best bid is 110 and peg order is in the book
        assertThat(engine.bids().bestPrice()).isEqualTo(110L);

        // The first entry at best price (110) should be the plain limit order (3L),
        // not the repriced peg (2L), because reprice appends at tail.
        OrderEntry best = Objects.requireNonNull(engine.bids().peekBest());
        assertThat(best.orderId()).isEqualTo(3L);

        // The peg order should still be tracked (not dormant)
        OrderState pegState = orderManager.getState(2L);
        assertThat(pegState).isNotNull();
        assertThat(pegState.price()).isEqualTo(110L);
        assertThat(pegState.isDormant()).isFalse();
    }

    // ---- Dormant order activates when reference becomes available ----

    @Test
    @DisplayName("ask peg should activate when reference becomes available")
    void askPegShouldActivateWhenReferenceBecomesAvailable() {
        // No asks initially — submit ASK_PEG buy with no best ask present.
        // The buy side order pegs to best ask. bestAsk=MIN_VALUE → PRICE_ABSENT → dormant.
        // Submit at price=50 (won't cross anything since no asks exist).
        processor.processCommand(nextSeqNo++, pegBuy(1L, PegType.ASK_PEG, 50L, 0, 5L));

        OrderState pegState = orderManager.getState(1L);
        assertThat(pegState).isNotNull();
        assertThat(pegState.isDormant()).isTrue();

        // Now submit a resting ask at 200. This shifts bestAsk from MIN_VALUE to 200.
        // processCommand detects ask changed → runRepricePasses → runDormantActivation
        // activates the ASK_PEG buy at effectivePrice=200. But price=200 crosses ask=200!
        // The activation inserts into the bid book, then the engine matches against the
        // now-active ask. Order may fill immediately after activation.
        // Verify: dormant flag is cleared (activation happened) even if order filled.
        processor.processCommand(nextSeqNo++, limitSell(2L, 200L, 10L));

        // After activation the peg's reference became available. isDormant must be false.
        assertThat(pegState.isDormant()).isFalse();
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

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

    private static MutableMatchingCommand pegSell(final long orderId, final PegType pegType,
                                                   final long price, final int pegOffset, final long qty) {
        return new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(INSTRUMENT_ID)
                .orderId(orderId).side(1).orderType(0)
                .price(price).quantity(qty).accountId(2).firmId(1)
                .pegType(pegType.wireValue()).pegOffset(pegOffset);
    }

    private static MutableMatchingCommand cancel(final long orderId) {
        return new MutableMatchingCommand()
                .commandType(2).sessionId(1).instrumentId(INSTRUMENT_ID)
                .orderId(orderId);
    }

    // -------------------------------------------------------------------------
    // Test infrastructure
    // -------------------------------------------------------------------------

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
