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

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.NonContPhaseAction;
import com.soliscode.market.api.OffsetMode;
import com.soliscode.market.api.PegConfig;
import com.soliscode.market.api.PegType;
import com.soliscode.market.api.PostCloseMode;
import com.soliscode.market.api.Side;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.UnavailableRefAction;

import static org.assertj.core.api.Assertions.assertThat;

/// Unit tests for `InstrumentProcessor.computeEffectivePrice`.
///
/// The method is package-private so tests live in the same package.
/// All prices are fixed-point × 10,000 (e.g. 100.0000 = 1_000_000).
/// One tick = 10_000 (representing 1.0000 in fixed-point).
@Tag("unit")
class PegEffectivePriceTest {

    /// Sentinel returned by `computeEffectivePrice` when the reference is absent.
    private static final long PRICE_ABSENT = -1L;

    /// One tick at the standard test tick size.
    private static final long TICK = 10_000L;

    private InstrumentProcessor processor;
    private OrderStatePool statePool;

    @BeforeEach
    @SuppressWarnings("NullAway")
    void setUp() {
        statePool = new OrderStatePool(64);
        StopEntryPool stopEntryPool = new StopEntryPool(16);
        @SuppressWarnings("unchecked")
        ArrayDequePool<StopEntry> stopDequePool = new ArrayDequePool<>(16, 4);
        StopList stopList = new StopList(8, 16, stopEntryPool, stopDequePool, 4);

        OrderManager orderManager = new OrderManager(64, statePool, stopList);
        ClobMatchingEngine engine = EngineFixtures.defaultEngine();

        InstrumentStateStore stateStore = new InstrumentStateStore(1, TradingState.CONTINUOUS);
        BookChangedBufferPool bookChangedPool = new BookChangedBufferPool(8, 5);
        ClosingPriceStore closingPriceStore = new ClosingPriceStore(4);
        AuctionManager auctionManager = new AuctionManager(
                MaxVolumeAuctionStrategy.INSTANCE, closingPriceStore, 1);
        PostCloseManager postCloseManager = new PostCloseManager(
                PostCloseMode.NO_ENTRY, closingPriceStore);

        Transport<MatchingCommand, MatchingEvent>[] sessionTransports = new Transport[1];
        Arrays.fill(sessionTransports, new NoopTransport<>());

        processor = new InstrumentProcessor(
                1,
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

        // Enable all peg types; tick size = 10,000 (1 price unit in fixed-point × 10,000)
        PegConfig config = new PegConfig(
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

        DormantEntryPool dormantPool = new DormantEntryPool(64);
        DormantPegList dormantList = new DormantPegList(64, dormantPool);
        processor.initPegSupport(config, dormantList, 64, TICK);
    }

    // -------------------------------------------------------------------------
    // BID_PEG
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("should return best bid for bid peg zero offset")
    void shouldReturnBestBidForBidPegZeroOffset() {
        long bestBid = 1_000_000L; // 100.0000
        long bestAsk = 1_010_000L; // 101.0000

        OrderState state = newState(PegType.BID_PEG, Side.BUY, 0, 0L);
        long price = processor.computeEffectivePrice(state, bestBid, bestAsk);

        assertThat(price).isEqualTo(bestBid);
    }

    @Test
    @DisplayName("should return best bid plus tick for bid peg positive offset")
    void shouldReturnBestBidPlusTickForBidPegPositiveOffset() {
        long bestBid = 1_000_000L;
        long bestAsk = 1_010_000L;

        OrderState state = newState(PegType.BID_PEG, Side.BUY, +1, 0L);
        long price = processor.computeEffectivePrice(state, bestBid, bestAsk);

        assertThat(price).isEqualTo(bestBid + TICK);
    }

    @Test
    @DisplayName("should return best bid minus tick for bid peg negative offset")
    void shouldReturnBestBidMinusTickForBidPegNegativeOffset() {
        long bestBid = 1_000_000L;
        long bestAsk = 1_010_000L;

        OrderState state = newState(PegType.BID_PEG, Side.BUY, -1, 0L);
        long price = processor.computeEffectivePrice(state, bestBid, bestAsk);

        assertThat(price).isEqualTo(bestBid - TICK);
    }

    @Test
    @DisplayName("should return price absent for bid peg when best bid unavailable")
    void shouldReturnPriceAbsentForBidPegWhenBestBidUnavailable() {
        long bestAsk = 1_010_000L;

        // bestBid = Long.MIN_VALUE signals no bids on the book
        OrderState state = newState(PegType.BID_PEG, Side.BUY, 0, 0L);
        long price = processor.computeEffectivePrice(state, Long.MIN_VALUE, bestAsk);

        assertThat(price).isEqualTo(PRICE_ABSENT);
    }

    @Test
    @DisplayName("should return price absent for bid peg when best bid is zero")
    void shouldReturnPriceAbsentForBidPegWhenBestBidIsZero() {
        long bestAsk = 1_010_000L;

        OrderState state = newState(PegType.BID_PEG, Side.BUY, 0, 0L);
        long price = processor.computeEffectivePrice(state, 0L, bestAsk);

        assertThat(price).isEqualTo(PRICE_ABSENT);
    }

    // -------------------------------------------------------------------------
    // ASK_PEG
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("should return best ask for ask peg zero offset")
    void shouldReturnBestAskForAskPegZeroOffset() {
        long bestBid = 1_000_000L;
        long bestAsk = 1_010_000L;

        OrderState state = newState(PegType.ASK_PEG, Side.SELL, 0, 0L);
        long price = processor.computeEffectivePrice(state, bestBid, bestAsk);

        assertThat(price).isEqualTo(bestAsk);
    }

    @Test
    @DisplayName("should return best ask plus tick for ask peg positive offset")
    void shouldReturnBestAskPlusTickForAskPegPositiveOffset() {
        long bestBid = 1_000_000L;
        long bestAsk = 1_010_000L;

        OrderState state = newState(PegType.ASK_PEG, Side.SELL, +1, 0L);
        long price = processor.computeEffectivePrice(state, bestBid, bestAsk);

        assertThat(price).isEqualTo(bestAsk + TICK);
    }

    @Test
    @DisplayName("should return best ask minus tick for ask peg negative offset")
    void shouldReturnBestAskMinusTickForAskPegNegativeOffset() {
        long bestBid = 1_000_000L;
        long bestAsk = 1_010_000L;

        OrderState state = newState(PegType.ASK_PEG, Side.SELL, -1, 0L);
        long price = processor.computeEffectivePrice(state, bestBid, bestAsk);

        assertThat(price).isEqualTo(bestAsk - TICK);
    }

    @Test
    @DisplayName("should return price absent for ask peg when best ask unavailable")
    void shouldReturnPriceAbsentForAskPegWhenBestAskUnavailable() {
        long bestBid = 1_000_000L;

        OrderState state = newState(PegType.ASK_PEG, Side.SELL, 0, 0L);
        long price = processor.computeEffectivePrice(state, bestBid, Long.MIN_VALUE);

        assertThat(price).isEqualTo(PRICE_ABSENT);
    }

    // -------------------------------------------------------------------------
    // MID_PEG — midpoint rounding
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("should return exact midpoint for mid peg buy when even spread")
    void shouldReturnExactMidpointForMidPegBuyWhenEvenSpread() {
        // bid=1_000_000 ask=1_020_000 → sum=2_020_000 → mid=1_010_000 (exact)
        long bestBid = 1_000_000L;
        long bestAsk = 1_020_000L;

        OrderState state = newState(PegType.MID_PEG, Side.BUY, 0, 0L);
        long price = processor.computeEffectivePrice(state, bestBid, bestAsk);

        assertThat(price).isEqualTo(1_010_000L);
    }

    @Test
    @DisplayName("should floor to tick for mid peg buy when odd spread")
    void shouldFloorToTickForMidPegBuyWhenOddSpread() {
        // bid=1_000_000, ask=1_015_000 → sum=2_015_000 → half=1_007_500
        // floor to tick (10_000): 1_000_000
        long bestBid = 1_000_000L;
        long bestAsk = 1_015_000L;

        OrderState state = newState(PegType.MID_PEG, Side.BUY, 0, 0L);
        long price = processor.computeEffectivePrice(state, bestBid, bestAsk);

        assertThat(price).isEqualTo(1_000_000L);
    }

    @Test
    @DisplayName("should ceil to tick for mid peg sell when odd spread")
    void shouldCeilToTickForMidPegSellWhenOddSpread() {
        // bid=1_000_000, ask=1_015_000 → sum=2_015_000 → half=1_007_500
        // ceil to tick (10_000): 1_010_000
        long bestBid = 1_000_000L;
        long bestAsk = 1_015_000L;

        OrderState state = newState(PegType.MID_PEG, Side.SELL, 0, 0L);
        long price = processor.computeEffectivePrice(state, bestBid, bestAsk);

        assertThat(price).isEqualTo(1_010_000L);
    }

    @Test
    @DisplayName("should return midpoint plus tick for mid peg positive offset")
    void shouldReturnMidpointPlusTickForMidPegPositiveOffset() {
        long bestBid = 1_000_000L;
        long bestAsk = 1_020_000L; // exact mid = 1_010_000

        OrderState state = newState(PegType.MID_PEG, Side.BUY, +1, 0L);
        long price = processor.computeEffectivePrice(state, bestBid, bestAsk);

        assertThat(price).isEqualTo(1_020_000L);
    }

    @Test
    @DisplayName("should return price absent for mid peg when bid unavailable")
    void shouldReturnPriceAbsentForMidPegWhenBidUnavailable() {
        OrderState state = newState(PegType.MID_PEG, Side.BUY, 0, 0L);
        long price = processor.computeEffectivePrice(state, Long.MIN_VALUE, 1_010_000L);

        assertThat(price).isEqualTo(PRICE_ABSENT);
    }

    @Test
    @DisplayName("should return price absent for mid peg when ask unavailable")
    void shouldReturnPriceAbsentForMidPegWhenAskUnavailable() {
        OrderState state = newState(PegType.MID_PEG, Side.BUY, 0, 0L);
        long price = processor.computeEffectivePrice(state, 1_000_000L, Long.MIN_VALUE);

        assertThat(price).isEqualTo(PRICE_ABSENT);
    }

    // -------------------------------------------------------------------------
    // MARKET_PEG
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("should return best ask for market peg buy zero offset")
    void shouldReturnBestAskForMarketPegBuyZeroOffset() {
        // Market-peg buy pegs to best ask
        long bestBid = 1_000_000L;
        long bestAsk = 1_010_000L;

        OrderState state = newState(PegType.MARKET_PEG, Side.BUY, 0, 0L);
        long price = processor.computeEffectivePrice(state, bestBid, bestAsk);

        assertThat(price).isEqualTo(bestAsk);
    }

    @Test
    @DisplayName("should return best bid for market peg sell zero offset")
    void shouldReturnBestBidForMarketPegSellZeroOffset() {
        // Market-peg sell pegs to best bid
        long bestBid = 1_000_000L;
        long bestAsk = 1_010_000L;

        OrderState state = newState(PegType.MARKET_PEG, Side.SELL, 0, 0L);
        long price = processor.computeEffectivePrice(state, bestBid, bestAsk);

        assertThat(price).isEqualTo(bestBid);
    }

    @Test
    @DisplayName("should return price absent for market peg buy when ask unavailable")
    void shouldReturnPriceAbsentForMarketPegBuyWhenAskUnavailable() {
        OrderState state = newState(PegType.MARKET_PEG, Side.BUY, 0, 0L);
        long price = processor.computeEffectivePrice(state, 1_000_000L, Long.MIN_VALUE);

        assertThat(price).isEqualTo(PRICE_ABSENT);
    }

    @Test
    @DisplayName("should return price absent for market peg sell when bid unavailable")
    void shouldReturnPriceAbsentForMarketPegSellWhenBidUnavailable() {
        OrderState state = newState(PegType.MARKET_PEG, Side.SELL, 0, 0L);
        long price = processor.computeEffectivePrice(state, Long.MIN_VALUE, 1_010_000L);

        assertThat(price).isEqualTo(PRICE_ABSENT);
    }

    // -------------------------------------------------------------------------
    // Price cap (pegLimitPrice)
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("should clamp to cap for bid peg buy when raw price exceeds cap")
    void shouldClampToCapForBidPegBuyWhenRawPriceExceedsCap() {
        // BID_PEG buy: raw = bestBid + 3 ticks; cap at bestBid + 2 ticks
        long bestBid = 1_000_000L;
        long cap = bestBid + 2 * TICK; // 1_020_000

        OrderState state = newState(PegType.BID_PEG, Side.BUY, +3, cap);
        long price = processor.computeEffectivePrice(state, bestBid, Long.MIN_VALUE);

        assertThat(price).isEqualTo(cap);
    }

    @Test
    @DisplayName("should not clamp for bid peg buy when raw price below cap")
    void shouldNotClampForBidPegBuyWhenRawPriceBelowCap() {
        long bestBid = 1_000_000L;
        long cap = bestBid + 5 * TICK; // cap is generous

        OrderState state = newState(PegType.BID_PEG, Side.BUY, +2, cap);
        long price = processor.computeEffectivePrice(state, bestBid, Long.MIN_VALUE);

        assertThat(price).isEqualTo(bestBid + 2 * TICK);
    }

    @Test
    @DisplayName("should clamp to cap for ask peg sell when raw price below floor")
    void shouldClampToCapForAskPegSellWhenRawPriceBelowFloor() {
        // ASK_PEG sell: raw = bestAsk - 3 ticks; floor (cap) = bestAsk - 2 ticks
        long bestAsk = 1_010_000L;
        long floor = bestAsk - 2 * TICK; // 990_000

        OrderState state = newState(PegType.ASK_PEG, Side.SELL, -3, floor);
        long price = processor.computeEffectivePrice(state, Long.MIN_VALUE, bestAsk);

        assertThat(price).isEqualTo(floor);
    }

    @Test
    @DisplayName("should return price absent when raw price is non positive")
    void shouldReturnPriceAbsentWhenRawPriceIsNonPositive() {
        // offset so large negative that raw becomes <= 0
        OrderState state = newState(PegType.BID_PEG, Side.BUY, -200, 0L);
        long price = processor.computeEffectivePrice(state, TICK, Long.MIN_VALUE);

        // raw = TICK + (-200 * TICK) = -199 * TICK < 0
        assertThat(price).isEqualTo(PRICE_ABSENT);
    }

    @Test
    @DisplayName("should not apply cap when peg limit price is zero")
    void shouldNotApplyCapWhenPegLimitPriceIsZero() {
        // zero cap means no clamping
        long bestBid = 1_000_000L;

        OrderState state = newState(PegType.BID_PEG, Side.BUY, +5, 0L);
        long price = processor.computeEffectivePrice(state, bestBid, Long.MIN_VALUE);

        assertThat(price).isEqualTo(bestBid + 5 * TICK);
    }

    // -------------------------------------------------------------------------
    // Per-instrument tick size
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("should scale offset by custom tick size")
    void shouldScaleOffsetByCustomTickSize() {
        // tick = 50_000 (5.0000 in fixed-point); BID_PEG buy, offset=+2 → raw = bid + 2*50_000
        InstrumentProcessor proc = processorWithTick(50_000L);
        long bestBid = 1_000_000L;

        OrderState state = newState(PegType.BID_PEG, Side.BUY, +2, 0L);
        long price = proc.computeEffectivePrice(state, bestBid, Long.MIN_VALUE);

        assertThat(price).isEqualTo(1_100_000L);
    }

    @Test
    @DisplayName("should round midpoint to custom tick")
    void shouldRoundMidpointToCustomTick() {
        // tick = 50_000; bid=1_000_000, ask=1_075_000 → half=1_037_500
        // floor to 50_000: 1_000_000
        InstrumentProcessor proc = processorWithTick(50_000L);
        long bestBid = 1_000_000L;
        long bestAsk = 1_075_000L;

        OrderState state = newState(PegType.MID_PEG, Side.BUY, 0, 0L);
        long price = proc.computeEffectivePrice(state, bestBid, bestAsk);

        assertThat(price).isEqualTo(1_000_000L);
    }

    @SuppressWarnings("NullAway")
    private InstrumentProcessor processorWithTick(final long tickSize) {
        OrderStatePool pool = new OrderStatePool(64);
        StopEntryPool stopPool = new StopEntryPool(16);
        @SuppressWarnings("unchecked")
        ArrayDequePool<StopEntry> stopDequePool = new ArrayDequePool<>(16, 4);
        StopList stopList = new StopList(8, 16, stopPool, stopDequePool, 4);
        OrderManager om = new OrderManager(64, pool, stopList);
        ClobMatchingEngine eng = EngineFixtures.defaultEngine();
        InstrumentStateStore stateStore = new InstrumentStateStore(1, TradingState.CONTINUOUS);
        BookChangedBufferPool bookChangedPool = new BookChangedBufferPool(8, 5);
        ClosingPriceStore cps = new ClosingPriceStore(4);
        AuctionManager auctionManager = new AuctionManager(
                MaxVolumeAuctionStrategy.INSTANCE, cps, 1);
        PostCloseManager postCloseManager = new PostCloseManager(PostCloseMode.NO_ENTRY, cps);
        @SuppressWarnings("unchecked")
        Transport<MatchingCommand, MatchingEvent>[] sessionTransports = new Transport[1];
        Arrays.fill(sessionTransports, new NoopTransport<>());
        InstrumentProcessor proc = new InstrumentProcessor(
                1, om, eng, stopList, bookChangedPool, stateStore,
                auctionManager, null, postCloseManager, cps, PostCloseMode.NO_ENTRY,
                new NoopTransport<>(), sessionTransports,
                (Transport<?, BookChanged>) null, null,
                new StubSyntheticCommand(), null, null);
        PegConfig config = new PegConfig(
                true,
                Set.of(PegType.BID_PEG.wireValue(), PegType.ASK_PEG.wireValue(),
                        PegType.MID_PEG.wireValue(), PegType.MARKET_PEG.wireValue()),
                OffsetMode.NO_OFFSET, UnavailableRefAction.ACCEPT_AND_HOLD,
                NonContPhaseAction.HOLD_DORMANT, 8);
        DormantEntryPool dormantPool = new DormantEntryPool(64);
        proc.initPegSupport(config, new DormantPegList(64, dormantPool), 64, tickSize);
        return proc;
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private OrderState newState(final PegType pegType, final Side side, final int pegOffset, final long pegLimitPrice) {
        OrderState state = statePool.claim();
        if (state == null) {
            throw new IllegalStateException("OrderStatePool exhausted in test setup");
        }
        state.reset();
        state.pegType(pegType.wireValue())
             .side(side.wireValue())
             .pegOffset(pegOffset)
             .pegLimitPrice(pegLimitPrice);
        return state;
    }

    // -------------------------------------------------------------------------
    // Minimal stubs
    // -------------------------------------------------------------------------

    private static final class NoopTransport<C, E> implements Transport<C, E> {
        @Override public boolean send(final C command) { return true; }
        @Override public @Nullable E poll() { return null; }
        @Override public int drain(final Consumer<E> handler, final int limit) { return 0; }
        @Override public void close() {}
    }

    private static final class StubSyntheticCommand implements SyntheticMatchingCommand {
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
        @Override public StubSyntheticCommand receiptTimestampNs(final long v) { receiptTimestampNs = v; return this; }
        @Override public StubSyntheticCommand clOrdId(final String v) { clOrdId = v != null ? v : ""; return this; }
        @Override public void reset() {
            commandType = 0; sessionId = 0; instrumentId = 0; orderId = 0;
            side = 0; orderType = 0; accountId = 0; firmId = 0;
            price = 0; stopPrice = 0; quantity = 0; displayQuantity = 0;
            minQuantity = 0; receiptTimestampNs = 0; clOrdId = "";
        }
    }
}
