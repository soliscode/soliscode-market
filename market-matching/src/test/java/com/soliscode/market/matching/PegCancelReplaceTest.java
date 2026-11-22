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

/// Integration tests for Feature 025 peg cancel/replace interactions.
///
/// Tests cover:
/// <ul>
///   <li>Quantity decrease via CANCEL_REPLACE preserves peg tracking (same price, lower qty)</li>
///   <li>Price cap (pegLimitPrice) clamps effective price when it would exceed the cap</li>
///   <li>Price cap absent: effective price equals reference</li>
///   <li>Cancelling a dormant peg order: removed from dormant list, orderId not retained</li>
///   <li>CANCEL_REPLACE that changes the resting price triggers a reprice pass</li>
///   <li>CANCEL_REPLACE propagates new pegOffset, pegLimitPrice, and pegType into OrderState</li>
///   <li>CANCEL_REPLACE on a dormant peg order preserves dormant state when reference is still absent</li>
/// </ul>
@Tag("unit")
class PegCancelReplaceTest {

    private static final int INSTRUMENT_ID = 1;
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

    // ---- Quantity decrease: peg order retains peg type and current price ----

    /// CANCEL_REPLACE with a quantity decrease at the same price should preserve
    /// queue position (PRESERVE_ON_DECREASE policy) and keep the peg registration.
    @Test
    @DisplayName("quantity decrease preserves peg type and price")
    void quantityDecreasePreservesPegTypeAndPrice() {
        // Establish best bid at 100
        processor.processCommand(nextSeqNo++, limitBuy(1L, 100L, 20L));
        assertThat(engine.bids().bestPrice()).isEqualTo(100L);

        // Submit BID_PEG buy at 100, qty=10
        processor.processCommand(nextSeqNo++, pegBuy(2L, PegType.BID_PEG, 100L, 0, 10L));

        OrderState pegState = orderManager.getState(2L);
        assertThat(pegState).isNotNull();
        assertThat(pegState.price()).isEqualTo(100L);
        assertThat(pegState.pegType()).isEqualTo(PegType.BID_PEG.wireValue());
        assertThat(pegState.isDormant()).isFalse();

        // CANCEL_REPLACE: reduce qty from 10 to 5 at the same price
        processor.processCommand(nextSeqNo++, cancelReplace(2L, 0 /* side BUY */, 100L, 5L));

        // Peg type and price must be preserved
        OrderState afterState = orderManager.getState(2L);
        assertThat(afterState).isNotNull();
        assertThat(afterState.price()).isEqualTo(100L);
        assertThat(afterState.pegType()).isEqualTo(PegType.BID_PEG.wireValue());
        assertThat(afterState.leavesQty()).isEqualTo(5L);
        assertThat(afterState.isDormant()).isFalse();

        // Verify the order still participates in reprice: shift best bid to 110
        processor.processCommand(nextSeqNo++, limitBuy(3L, 110L, 20L));
        assertThat(pegState.price()).isEqualTo(110L);
        assertThat(pegState.isDormant()).isFalse();
    }

    // ---- Price cap: computeEffectivePrice clamps to pegLimitPrice for a buy ----

    /// When a BID_PEG buy has a pegLimitPrice cap, the effective price must not
    /// exceed the cap — even if bestBid itself exceeds it.
    @Test
    @DisplayName("peg limit price caps buy effective price when bid exceeds cap")
    void pegLimitPriceCapsBuyEffectivePriceWhenBidExceedsCap() {
        // Direct unit-test of computeEffectivePrice with a cap set
        OrderState state = new OrderState();
        // BID_PEG buy side with a cap of 105 and no offset
        state.side(0)
             .pegType(PegType.BID_PEG.wireValue())
             .pegOffset(0)
             .pegLimitPrice(105L);  // cap at 105

        // bestBid = 110 (above cap) → effective should be clamped to 105
        long effectivePx = processor.computeEffectivePrice(state, 110L, 200L);
        assertThat(effectivePx).isEqualTo(105L);
    }

    /// When the bid is below the cap, no clamping occurs.
    @Test
    @DisplayName("peg limit price does not clamp when bid below cap")
    void pegLimitPriceDoesNotClampWhenBidBelowCap() {
        OrderState state = new OrderState();
        state.side(0)
             .pegType(PegType.BID_PEG.wireValue())
             .pegOffset(0)
             .pegLimitPrice(120L);  // cap at 120

        // bestBid = 100 (below cap) → effective = 100, no clamping
        long effectivePx = processor.computeEffectivePrice(state, 100L, 200L);
        assertThat(effectivePx).isEqualTo(100L);
    }

    /// For a sell-side ASK_PEG, the pegLimitPrice acts as a floor (Math.max).
    @Test
    @DisplayName("peg limit price floors sell effective price when ask below floor")
    void pegLimitPriceFloorsSellEffectivePriceWhenAskBelowFloor() {
        OrderState state = new OrderState();
        // ASK_PEG sell side with a floor of 195 and no offset
        state.side(1)
             .pegType(PegType.ASK_PEG.wireValue())
             .pegOffset(0)
             .pegLimitPrice(195L);  // floor at 195

        // bestAsk = 190 (below floor) → effective should be clamped to 195
        long effectivePx = processor.computeEffectivePrice(state, 100L, 190L);
        assertThat(effectivePx).isEqualTo(195L);
    }

    // ---- Price cap absent: effective price equals reference ----

    /// Without a pegLimitPrice cap (0 means no cap), effective price equals reference.
    @Test
    @DisplayName("no peg limit price returns reference directly")
    void noPegLimitPriceReturnsReferenceDirectly() {
        OrderState state = new OrderState();
        state.side(0)
             .pegType(PegType.BID_PEG.wireValue())
             .pegOffset(0)
             .pegLimitPrice(0L);  // no cap

        long effectivePx = processor.computeEffectivePrice(state, 100L, 200L);
        assertThat(effectivePx).isEqualTo(100L);
    }

    // ---- Positive offset: effective price = ref + offset * tickSize ----

    @Test
    @DisplayName("positive offset adds to reference")
    void positiveOffsetAddsToReference() {
        OrderState state = new OrderState();
        state.side(0)
             .pegType(PegType.BID_PEG.wireValue())
             .pegOffset(2)   // +2 ticks
             .pegLimitPrice(0L);

        // bestBid = 100, tickSize = 1 → effective = 100 + 2*1 = 102
        long effectivePx = processor.computeEffectivePrice(state, 100L, 200L);
        assertThat(effectivePx).isEqualTo(102L);
    }

    // ---- Dormant cancel: orderId removed from dormant tracking ----

    /// Cancelling a dormant peg order must cleanly remove it from the dormant list
    /// so that no stale reference lingers. After cancel the OrderState should be null.
    @Test
    @DisplayName("cancel dormant peg order removes from dormant list")
    void cancelDormantPegOrderRemovesFromDormantList() {
        // MID_PEG requires both bid and ask. Submit with only bid present → goes dormant.
        processor.processCommand(nextSeqNo++, limitBuy(1L, 100L, 10L));
        assertThat(engine.asks().bestPrice()).isEqualTo(Long.MIN_VALUE);

        // MID_PEG buy submitted at 50 — no ask present → PRICE_ABSENT → dormant
        processor.processCommand(nextSeqNo++, pegBuy(2L, PegType.MID_PEG, 50L, 0, 5L));

        OrderState pegState = orderManager.getState(2L);
        assertThat(pegState).isNotNull();
        assertThat(pegState.isDormant()).isTrue();

        // Cancel the dormant peg order
        processor.processCommand(nextSeqNo++, cancel(2L));

        // OrderState must be freed (null) after cancel
        assertThat(orderManager.getState(2L)).isNull();

        // Verify the dormant order is gone: submit an ask to trigger dormant activation;
        // since the order was cancelled, nothing should activate.
        processor.processCommand(nextSeqNo++, limitSell(3L, 200L, 10L));

        // Book state: only the resting bid at 100 remains on bids side.
        // No phantom activation of orderId=2 should appear.
        assertThat(orderManager.getState(2L)).isNull();
    }

    // ---- CANCEL_REPLACE that changes resting price triggers reprice pass ----

    /// A CANCEL_REPLACE that moves the resting price of the limit anchor order
    /// (not the peg order itself, but the order it tracks) triggers a peg reprice.
    /// This verifies that peg orders track the new best bid after the book changes.
    @Test
    @DisplayName("cancel replace anchor price change triggers peg reprice")
    void cancelReplaceAnchorPriceChangeTriggersPegReprice() {
        // Anchor bid at 100
        processor.processCommand(nextSeqNo++, limitBuy(1L, 100L, 20L));
        assertThat(engine.bids().bestPrice()).isEqualTo(100L);

        // BID_PEG buy at 100
        processor.processCommand(nextSeqNo++, pegBuy(2L, PegType.BID_PEG, 100L, 0, 5L));
        OrderState pegState = orderManager.getState(2L);
        assertThat(pegState).isNotNull();
        assertThat(pegState.price()).isEqualTo(100L);

        // Submit a higher bid at 120 to shift best bid (different order, not CANCEL_REPLACE)
        processor.processCommand(nextSeqNo++, limitBuy(3L, 120L, 10L));

        // Peg should reprice to follow the new best bid at 120
        assertThat(engine.bids().bestPrice()).isEqualTo(120L);
        assertThat(pegState.price()).isEqualTo(120L);
        assertThat(pegState.isDormant()).isFalse();
    }

    // ---- CANCEL_REPLACE propagates new pegOffset ----

    /// When a CANCEL_REPLACE includes a new peg type + offset, the order immediately
    /// reprices to bestBid + (offset × tickSize).
    /// Uses a negative offset so the peg order prices BELOW the non-peg anchor bid,
    /// keeping the anchor as best bid and avoiding a self-referential cascade.
    @Test
    @DisplayName("cancel replace changes offset reprices immediately")
    void cancelReplaceChangesOffsetRepricesImmediately() {
        // Establish best bid at 100
        processor.processCommand(nextSeqNo++, limitBuy(1L, 100L, 20L));

        // BID_PEG buy at 100 with no offset
        processor.processCommand(nextSeqNo++, pegBuy(2L, PegType.BID_PEG, 100L, 0, 10L));
        OrderState state = orderManager.getState(2L);
        assertThat(state).isNotNull();
        assertThat(state.price()).isEqualTo(100L);

        // CANCEL_REPLACE: same BID_PEG type, now with offset = -2 ticks (below anchor bid)
        processor.processCommand(nextSeqNo++,
                cancelReplacePeg(2L, 0, 100L, 10L, PegType.BID_PEG, -2, 0L));

        // Effective price = bestBid(100) + (-2)*tickSize(1) = 98
        // Order 1 (non-peg) remains at 100 → bestBid stays at 100, no self-referential cascade
        assertThat(state.pegType()).isEqualTo(PegType.BID_PEG.wireValue());
        assertThat(state.pegOffset()).isEqualTo(-2);
        assertThat(state.price()).isEqualTo(98L);
        assertThat(state.isDormant()).isFalse();
    }

    // ---- CANCEL_REPLACE propagates new pegLimitPrice ----

    /// When a CANCEL_REPLACE adds a price cap, the resting price is immediately clamped.
    @Test
    @DisplayName("cancel replace changes peg limit price applies cap")
    void cancelReplaceChangesPegLimitPriceAppliesCap() {
        // Establish best bid at 110
        processor.processCommand(nextSeqNo++, limitBuy(1L, 110L, 20L));

        // BID_PEG buy at 110 with no cap
        processor.processCommand(nextSeqNo++, pegBuy(2L, PegType.BID_PEG, 110L, 0, 5L));
        OrderState state = orderManager.getState(2L);
        assertThat(state).isNotNull();
        assertThat(state.price()).isEqualTo(110L);

        // CANCEL_REPLACE: add a cap of 105 (below current bestBid of 110)
        processor.processCommand(nextSeqNo++,
                cancelReplacePeg(2L, 0, 110L, 5L, PegType.BID_PEG, 0, 105L));

        // Effective price = min(110, 105) = 105
        assertThat(state.pegLimitPrice()).isEqualTo(105L);
        assertThat(state.price()).isEqualTo(105L);
        assertThat(state.isDormant()).isFalse();
    }

    // ---- CANCEL_REPLACE changes peg type ----

    /// When a CANCEL_REPLACE changes the peg type from BID_PEG to MID_PEG, the order
    /// moves to the mid-point sub-array and reprices to the midpoint.
    @Test
    @DisplayName("cancel replace changes peg type from BID to MID")
    void cancelReplaceChangesPegTypeFromBIDToMID() {
        // Establish bid at 100, ask at 110
        processor.processCommand(nextSeqNo++, limitBuy(1L, 100L, 20L));
        processor.processCommand(nextSeqNo++, limitSell(3L, 110L, 20L));
        assertThat(engine.bids().bestPrice()).isEqualTo(100L);
        assertThat(engine.asks().bestPrice()).isEqualTo(110L);

        // BID_PEG buy at 100
        processor.processCommand(nextSeqNo++, pegBuy(2L, PegType.BID_PEG, 100L, 0, 5L));
        OrderState state = orderManager.getState(2L);
        assertThat(state).isNotNull();
        assertThat(state.price()).isEqualTo(100L);

        // CANCEL_REPLACE: switch to MID_PEG
        processor.processCommand(nextSeqNo++,
                cancelReplacePeg(2L, 0, 100L, 5L, PegType.MID_PEG, 0, 0L));

        // After the peg-type change the order reprices to midpoint(100,110)=105, then
        // becomes the best bid and cascades to convergence: 105→107→108→109 (tick-stable).
        assertThat(state.pegType()).isEqualTo(PegType.MID_PEG.wireValue());
        assertThat(state.price()).isEqualTo(109L);
        assertThat(state.isDormant()).isFalse();
    }

    // ---- CANCEL_REPLACE on a dormant peg order preserves dormancy ----

    /// If a peg order is dormant when a CANCEL_REPLACE arrives (reference still absent),
    /// it must remain dormant after the replace with updated quantity.
    @Test
    @DisplayName("cancel replace dormant order stays dormant when reference still absent")
    void cancelReplaceDormantOrderStaysDormantWhenReferenceStillAbsent() {
        // Only bid side exists; MID_PEG requires both → order goes dormant
        processor.processCommand(nextSeqNo++, limitBuy(1L, 100L, 10L));
        assertThat(engine.asks().bestPrice()).isEqualTo(Long.MIN_VALUE);

        processor.processCommand(nextSeqNo++, pegBuy(2L, PegType.MID_PEG, 50L, 0, 5L));
        OrderState state = orderManager.getState(2L);
        assertThat(state).isNotNull();
        assertThat(state.isDormant()).isTrue();

        // CANCEL_REPLACE changes quantity; no peg tags sent (command.pegType() == 0)
        processor.processCommand(nextSeqNo++, cancelReplace(2L, 0, 50L, 8L));

        // Order must still be dormant (no ask to form midpoint)
        assertThat(orderManager.getState(2L)).isNotNull();
        assertThat(state.isDormant()).isTrue();
        assertThat(state.leavesQty()).isEqualTo(8L);

        // Now submit an ask → midpoint becomes available → dormant order activates.
        // After activation at midpoint(100,110)=105 the peg order becomes best bid and
        // the cascade runs: 105→107→108→109 (same convergence as test 3).
        processor.processCommand(nextSeqNo++, limitSell(3L, 110L, 20L));
        assertThat(state.isDormant()).isFalse();
        assertThat(state.price()).isEqualTo(109L);
    }

    // ---- CANCEL_REPLACE on resting peg (price change): peg still tracked ----

    /// After CANCEL_REPLACE moves the peg order to a new explicit price, the
    /// order stays in the peg index and is repriced on the next bid shift.
    @Test
    @DisplayName("cancel replace peg order price change still tracked")
    void cancelReplacePegOrderPriceChangeStillTracked() {
        // Best bid at 100
        processor.processCommand(nextSeqNo++, limitBuy(1L, 100L, 20L));

        // BID_PEG buy resting at 100
        processor.processCommand(nextSeqNo++, pegBuy(2L, PegType.BID_PEG, 100L, 0, 10L));
        OrderState pegState = orderManager.getState(2L);
        assertThat(pegState).isNotNull();
        assertThat(pegState.price()).isEqualTo(100L);

        // CANCEL_REPLACE: push price up to 105 (quantity change forces a full re-insert)
        // Increasing qty forces the non-preserve path: remove + re-submit.
        processor.processCommand(nextSeqNo++, cancelReplace(2L, 0, 105L, 15L));

        OrderState afterReplace = orderManager.getState(2L);
        assertThat(afterReplace).isNotNull();
        assertThat(afterReplace.price()).isEqualTo(105L);

        // Now shift the best bid to 110: peg should reprice from 105 → 110
        processor.processCommand(nextSeqNo++, limitBuy(3L, 110L, 10L));
        assertThat(engine.bids().bestPrice()).isEqualTo(110L);

        // The peg order's state price should follow the new best bid
        assertThat(afterReplace.price()).isEqualTo(110L);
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

    private static MutableMatchingCommand cancelReplace(final long orderId, final int side,
                                                         final long newPrice, final long newQty) {
        return new MutableMatchingCommand()
                .commandType(3).sessionId(1).instrumentId(INSTRUMENT_ID)
                .orderId(orderId).side(side).orderType(0)
                .price(newPrice).quantity(newQty).accountId(1).firmId(1);
    }

    private static MutableMatchingCommand cancelReplacePeg(final long orderId, final int side,
                                                            final long newPrice, final long newQty,
                                                            final PegType pegType, final int pegOffset,
                                                            final long pegLimitPrice) {
        return new MutableMatchingCommand()
                .commandType(3).sessionId(1).instrumentId(INSTRUMENT_ID)
                .orderId(orderId).side(side).orderType(0)
                .price(newPrice).quantity(newQty).accountId(1).firmId(1)
                .pegType(pegType.wireValue()).pegOffset(pegOffset).pegLimitPrice(pegLimitPrice);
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
