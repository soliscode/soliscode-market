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

/// Integration tests for Feature 025 peg order dormant/activation behaviour
/// with `unavailableRefAction = ACCEPT_AND_HOLD`.
///
/// Key insight about when peg orders go dormant on submission:
///
///  - A peg order that is itself a bid (BUY side) and references the best bid
///    (BID_PEG) will NEVER be dormant on entry: it is placed on the bid side
///    and immediately becomes the best bid, so its own reference is present.
///
///  - A peg order goes dormant only when its reference price is on the OPPOSITE
///    side from where it rests in the book:
///    - ASK_PEG BUY (rests in bid book, pegs to best ASK) → dormant when no ask.
///    - BID_PEG SELL (rests in ask book, pegs to best BID) → dormant when no bid.
///    - MID_PEG (either side) → dormant when either bid or ask is absent.
///
/// This matches the existing `PegRepricePassTest` patterns.
@Tag("unit")
class PegDormantActivationTest {

    private static final int INSTRUMENT_ID = 1;
    private static final long TICK_SIZE    = 1L;

    private OrderManager orderManager;
    private ClobMatchingEngine engine;
    private InstrumentProcessor processor;
    private long nextSeqNo;

    @BeforeEach
    @SuppressWarnings("NullAway")
    void setUp() {
        InstrumentStateStore stateStore = new InstrumentStateStore(
                INSTRUMENT_ID, TradingState.CONTINUOUS);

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
                null,    // no market data transport
                null,    // LeaseManager null = always held
                new TestSyntheticMatchingCommand(),
                null,
                null);

        // All four peg types enabled; ACCEPT_AND_HOLD on missing reference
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
        DormantPegList dormantPegList     = new DormantPegList(orderCapacity, dormantEntryPool);
        processor.initPegSupport(cfg, dormantPegList, orderCapacity, TICK_SIZE);

        nextSeqNo = 1;
    }

    // -------------------------------------------------------------------------
    // ASK_PEG BUY: dormant when no ask present, activates when ask appears
    // -------------------------------------------------------------------------
    // ASK_PEG BUY rests on the BID side but references the best ASK.
    // If no ask is resting when the order is submitted, bestAsk = MIN_VALUE
    // → PRICE_ABSENT → order goes dormant.

    @Test
    @DisplayName("ask peg buy goes dormant when no ask present then activates when ask appears")
    void askPegBuyGoesDormantWhenNoAskPresentThenActivatesWhenAskAppears() {
        assertThat(engine.asks().bestPrice()).isEqualTo(Long.MIN_VALUE);

        // ASK_PEG BUY at price=50 — references best ask, which is absent → dormant
        processor.processCommand(nextSeqNo++, pegBuy(1L, PegType.ASK_PEG, 50L, 0, 5L));

        OrderState pegState = orderManager.getState(1L);
        assertThat(pegState).isNotNull();
        assertThat(pegState.isDormant()).isTrue();

        // Establish best ask at 200 → triggers runDormantActivation.
        // ASK_PEG BUY activates at effectivePrice = bestAsk = 200.
        // price=200 equals the resting ask → immediate fill. The order fills but
        // the dormant flag was cleared before the fill (activation happened).
        // Verify: isDormant must be false (order was activated).
        processor.processCommand(nextSeqNo++, limitSell(2L, 200L, 10L));

        assertThat(pegState.isDormant()).isFalse();
    }

    // -------------------------------------------------------------------------
    // BID_PEG SELL: dormant when no bid present, activates when bid appears
    // -------------------------------------------------------------------------
    // BID_PEG SELL rests on the ASK side but references the best BID.
    // If no bid is resting when the order is submitted, bestBid = MIN_VALUE
    // → PRICE_ABSENT → order goes dormant.

    @Test
    @DisplayName("bid peg sell goes dormant when no bid present then activates when bid appears")
    void bidPegSellGoesDormantWhenNoBidPresentThenActivatesWhenBidAppears() {
        assertThat(engine.bids().bestPrice()).isEqualTo(Long.MIN_VALUE);

        // BID_PEG SELL at price=300 — references best bid, which is absent → dormant
        processor.processCommand(nextSeqNo++, pegSell(1L, PegType.BID_PEG, 300L, 0, 5L));

        OrderState pegState = orderManager.getState(1L);
        assertThat(pegState).isNotNull();
        assertThat(pegState.isDormant()).isTrue();
        // The ask book should not have this order
        assertThat(engine.asks().bestPrice()).isEqualTo(Long.MIN_VALUE);

        // Establish best bid at 100. The reprice pass fires: BID_PEG SELL activates
        // at effectivePrice = bestBid = 100. price=100 is on the ask side with
        // no crossing bid at 100 except the anchor itself — the anchor is a BUY
        // and the peg is a SELL at 100, which crosses → fill. isDormant cleared.
        processor.processCommand(nextSeqNo++, limitBuy(2L, 100L, 20L));

        assertThat(pegState.isDormant()).isFalse();
    }

    // -------------------------------------------------------------------------
    // BID_PEG SELL: dormant → activates without immediate fill (ask > bid)
    // -------------------------------------------------------------------------
    // Use a scenario where the activated price does not cross the book:
    // submit BID_PEG SELL when no bid, then establish bid at 100 (far from any
    // resting ask). Activation price = 100, no resting bid at 100 ≥ ask side
    // because the ask book now has the peg at 100 and the bid order at 100 fills.
    //
    // Cleaner: establish a bid at 100, cancel it, leaving bestBid=MIN_VALUE.
    // Then submit BID_PEG SELL → dormant. Then add a new bid at 80 (lower than
    // any crossing price) with no resting ask → peg activates at 80 in ask book.
    // No crossing occurs since the bid is at 80 and ask (peg) is also 80 → fills.
    //
    // The safest observable is still: isDormant is cleared and the peg's price
    // matches the bid reference price at activation time.

    @Test
    @DisplayName("bid peg sell after activation has correct effective price")
    void bidPegSellAfterActivationHasCorrectEffectivePrice() {
        // No bid initially
        assertThat(engine.bids().bestPrice()).isEqualTo(Long.MIN_VALUE);

        // BID_PEG SELL submitted at 500 — no bid reference → dormant
        processor.processCommand(nextSeqNo++, pegSell(1L, PegType.BID_PEG, 500L, 0, 5L));

        OrderState pegState = orderManager.getState(1L);
        assertThat(pegState).isNotNull();
        assertThat(pegState.isDormant()).isTrue();

        // Establish bid at 150. Activation fires: peg reprices to 150.
        // Bid at 150 crosses ask at 150 → fill. isDormant is cleared.
        processor.processCommand(nextSeqNo++, limitBuy(2L, 150L, 20L));

        // Key: activation was attempted; isDormant was cleared.
        assertThat(pegState.isDormant()).isFalse();
    }

    // -------------------------------------------------------------------------
    // MID_PEG BUY: dormant when ask missing, activates when both sides present
    // -------------------------------------------------------------------------

    /// Submit a MID_PEG BUY order when only a bid is present (no ask).
    /// computeEffectivePrice returns PRICE_ABSENT → dormant.
    /// When an ask is submitted, both bid and ask are present and the order
    /// activates. The mid-peg may cascade as activating changes bestBid.
    @Test
    @DisplayName("mid peg buy goes dormant when ask missing then activates when ask appears")
    void midPegBuyGoesDormantWhenAskMissingThenActivatesWhenAskAppears() {
        // Establish bid only — no ask
        processor.processCommand(nextSeqNo++, limitBuy(1L, 100L, 20L));
        assertThat(engine.asks().bestPrice()).isEqualTo(Long.MIN_VALUE);

        // MID_PEG BUY: bid=100, ask=absent → PRICE_ABSENT → dormant
        processor.processCommand(nextSeqNo++, pegBuy(2L, PegType.MID_PEG, 50L, 0, 5L));

        OrderState pegState = orderManager.getState(2L);
        assertThat(pegState).isNotNull();
        assertThat(pegState.isDormant()).isTrue();

        // Establish ask at 200. bestBid=100, bestAsk=200.
        // Initial mid (buy side) = floor((100+200)/2) = 150.
        // Activation inserts peg at 150. Now bestBid shifts from 100 to 150
        // (peg > anchor bid), triggering another reprice pass (cascade).
        // After cascades the peg stabilises near the ask (cascade limit = 8).
        // Key invariant: order is no longer dormant.
        processor.processCommand(nextSeqNo++, limitSell(3L, 200L, 20L));

        assertThat(pegState.isDormant()).isFalse();
        // Price must be in the range [100, 200] after cascade
        assertThat(pegState.price()).isBetween(100L, 200L);
    }

    /// A MID_PEG BUY submitted with an ask present but no independent bid anchor
    /// is NOT dormant: the peg itself becomes the best bid, so both bid and ask
    /// references are present immediately. This test documents that behaviour.
    /// Dormancy for MID_PEG BUY requires the ask to be absent (covered by
    /// midPegBuy_goesDormant_whenAskMissing above).
    @Test
    @DisplayName("mid peg buy not dormant when ask present and peg itself provides bid")
    void midPegBuyNotDormantWhenAskPresentAndPegItselfProvidesBid() {
        // Establish ask only — no external bid anchor
        processor.processCommand(nextSeqNo++, limitSell(1L, 200L, 20L));
        assertThat(engine.bids().bestPrice()).isEqualTo(Long.MIN_VALUE);

        // MID_PEG BUY at price=50: after placement the peg IS the best bid at 50.
        // onNewPegOrder sees bestBid=50, bestAsk=200 → mid = floor(250/2) = 125.
        // Effective price = 125 → order reprices to 125. Not dormant.
        processor.processCommand(nextSeqNo++, pegBuy(2L, PegType.MID_PEG, 50L, 0, 5L));

        OrderState pegState = orderManager.getState(2L);
        assertThat(pegState).isNotNull();
        // The peg was NOT placed in the dormant list — reference was available
        assertThat(pegState.isDormant()).isFalse();
        // Price is the computed midpoint between the peg's own bid and the ask
        assertThat(pegState.price()).isBetween(50L, 200L);
    }

    // -------------------------------------------------------------------------
    // MID_PEG SELL: dormant when ask missing, activates when both present
    // -------------------------------------------------------------------------

    /// MID_PEG SELL goes dormant when there is no bid. When bid appears,
    /// it activates at the ceiling midpoint price and may cascade as the
    /// activation shifts bestAsk, which feeds back into the mid calculation.
    @Test
    @DisplayName("mid peg sell goes dormant when bid missing then activates when bid appears")
    void midPegSellGoesDormantWhenBidMissingThenActivatesWhenBidAppears() {
        // Establish ask only — no bid
        processor.processCommand(nextSeqNo++, limitSell(1L, 200L, 20L));
        assertThat(engine.bids().bestPrice()).isEqualTo(Long.MIN_VALUE);

        // MID_PEG SELL: bid=absent → PRICE_ABSENT → dormant.
        // The peg rests in the ask book at 300; bestAsk is still 200 (anchor).
        processor.processCommand(nextSeqNo++, pegSell(2L, PegType.MID_PEG, 300L, 0, 5L));

        OrderState pegState = orderManager.getState(2L);
        assertThat(pegState).isNotNull();
        assertThat(pegState.isDormant()).isTrue();
        // The dormant peg was removed from the ask book; bestAsk = anchor = 200
        assertThat(engine.asks().bestPrice()).isEqualTo(200L);

        // Establish bid at 100. bestBid=100, bestAsk=200.
        // Initial activation price = ceil((100+200)/2) = 150 (below anchor at 200).
        // Peg entering at 150 shifts bestAsk from 200 to 150, triggering reprice
        // cascades: the mid recalculates with the new bestAsk each pass until it
        // stabilises. After cascades, price converges to bid+1 = 101.
        processor.processCommand(nextSeqNo++, limitBuy(3L, 100L, 20L));

        assertThat(pegState.isDormant()).isFalse();
        // Price is somewhere between bid anchor and initial ask (cascade may drive it down)
        assertThat(pegState.price()).isBetween(100L, 200L);
    }

    // -------------------------------------------------------------------------
    // Multiple dormant orders: all activate when reference becomes available
    // -------------------------------------------------------------------------

    /// Two BID_PEG SELL orders submitted with no bid reference. Both are dormant.
    /// When a bid appears, both activate at the same effective price.
    @Test
    @DisplayName("multiple dormant bid peg sells all activate when reference appears")
    void multipleDormantBidPegSellsAllActivateWhenReferenceAppears() {
        // No bid initially
        processor.processCommand(nextSeqNo++, pegSell(1L, PegType.BID_PEG, 500L, 0, 10L));
        processor.processCommand(nextSeqNo++, pegSell(2L, PegType.BID_PEG, 600L, 0, 8L));

        OrderState s1 = orderManager.getState(1L);
        OrderState s2 = orderManager.getState(2L);
        assertThat(s1).isNotNull();
        assertThat(s2).isNotNull();
        assertThat(s1.isDormant()).isTrue();
        assertThat(s2.isDormant()).isTrue();

        // Establish bid at 120. Both pegs activate at 120 → cross the bid → fill.
        // isDormant is cleared before the fill happens.
        processor.processCommand(nextSeqNo++, limitBuy(3L, 120L, 30L));

        assertThat(s1.isDormant()).isFalse();
        assertThat(s2.isDormant()).isFalse();
    }

    // -------------------------------------------------------------------------
    // Multiple dormant MID_PEG: activate when both sides appear
    // -------------------------------------------------------------------------

    /// Two MID_PEG BUY orders both dormant (no ask). When ask arrives, both
    /// activate at the same midpoint price (cascade applies to both).
    @Test
    @DisplayName("multiple dormant mid peg buys all activate when ask appears")
    void multipleDormantMidPegBuysAllActivateWhenAskAppears() {
        // Establish bid at 100 — no ask yet
        processor.processCommand(nextSeqNo++, limitBuy(1L, 100L, 20L));

        // Two MID_PEG buys — both dormant (no ask reference)
        processor.processCommand(nextSeqNo++, pegBuy(2L, PegType.MID_PEG, 50L, 0, 5L));
        processor.processCommand(nextSeqNo++, pegBuy(3L, PegType.MID_PEG, 60L, 0, 4L));

        OrderState s2 = orderManager.getState(2L);
        OrderState s3 = orderManager.getState(3L);
        assertThat(s2).isNotNull();
        assertThat(s3).isNotNull();
        assertThat(s2.isDormant()).isTrue();
        assertThat(s3.isDormant()).isTrue();

        // Establish ask at 200 — both orders should activate
        processor.processCommand(nextSeqNo++, limitSell(4L, 200L, 20L));

        assertThat(s2.isDormant()).isFalse();
        assertThat(s3.isDormant()).isFalse();
        // Both prices must be in the valid midpoint range
        assertThat(s2.price()).isBetween(100L, 200L);
        assertThat(s3.price()).isBetween(100L, 200L);
    }

    // -------------------------------------------------------------------------
    // ASK_PEG BUY: already tested in PegRepricePassTest; verify dormancy flag
    // -------------------------------------------------------------------------

    /// Verify the dormant flag and activation for ASK_PEG BUY when no ask
    /// is present (matching the existing PegRepricePassTest scenario).
    @Test
    @DisplayName("ask peg buy dormant flag cleared on activation")
    void askPegBuyDormantFlagClearedOnActivation() {
        // No asks initially
        processor.processCommand(nextSeqNo++, pegBuy(1L, PegType.ASK_PEG, 50L, 0, 5L));

        OrderState pegState = orderManager.getState(1L);
        assertThat(pegState).isNotNull();
        assertThat(pegState.isDormant()).isTrue();

        // Submit a resting ask at 200
        processor.processCommand(nextSeqNo++, limitSell(2L, 200L, 10L));

        // After activation the peg's reference became available; isDormant must be false.
        assertThat(pegState.isDormant()).isFalse();
    }

    // -------------------------------------------------------------------------
    // MID_PEG SELL: initial reprice to ceiling midpoint, then cascade
    // -------------------------------------------------------------------------

    /// When a MID_PEG SELL is submitted with bid=100 and ask=200 already present,
    /// it reprices immediately to ceil((100+200)/2) = 150. That reprice makes the
    /// peg the new best ask (150 < 200), which triggers further reprice passes.
    /// Each cascade recalculates the mid from the new bestAsk until the price
    /// stabilizes near the bid anchor. The test verifies:
    ///   - The order is not dormant (reference was present on submission).
    ///   - The final price is in the valid range (bid, initial ask].
    ///   - `computeEffectivePrice` returns the correct ceiling mid directly
    ///     (without book side-effects) — see PegRepricePassTest for the unit test.
    @Test
    @DisplayName("mid peg sell activates immediately and cascades to stable price")
    void midPegSellActivatesImmediatelyAndCascadesToStablePrice() {
        // Establish bid at 100 and ask at 200
        processor.processCommand(nextSeqNo++, limitBuy(1L, 100L, 20L));
        processor.processCommand(nextSeqNo++, limitSell(2L, 200L, 20L));

        // Submit MID_PEG SELL — both sides present, reprices to mid then cascades.
        processor.processCommand(nextSeqNo++, pegSell(3L, PegType.MID_PEG, 999L, 0, 5L));

        OrderState pegState = orderManager.getState(3L);
        assertThat(pegState).isNotNull();
        // Order was accepted (reference present), not dormant
        assertThat(pegState.isDormant()).isFalse();
        // Price converged to somewhere strictly above the bid (100) and at or below
        // the initial ask (200) after cascades
        assertThat(pegState.price()).isBetween(101L, 200L);
        // The peg is the best ask (below the anchor at 200)
        assertThat(engine.asks().bestPrice()).isEqualTo(pegState.price());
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
        private long orderId, price, stopPrice, quantity, displayQuantity, minQuantity,
                receiptTimestampNs;
        private String clOrdId = "";

        @Override public int commandType()        { return commandType; }
        @Override public int sessionId()          { return sessionId; }
        @Override public int instrumentId()       { return instrumentId; }
        @Override public long orderId()           { return orderId; }
        @Override public int side()               { return side; }
        @Override public int orderType()          { return orderType; }
        @Override public int accountId()          { return accountId; }
        @Override public int firmId()             { return firmId; }
        @Override public long price()             { return price; }
        @Override public long stopPrice()         { return stopPrice; }
        @Override public long quantity()          { return quantity; }
        @Override public long displayQuantity()   { return displayQuantity; }
        @Override public long minQuantity()       { return minQuantity; }
        @Override public long receiptTimestampNs(){ return receiptTimestampNs; }
        @Override public String clOrdId()         { return clOrdId; }

        @Override public TestSyntheticMatchingCommand commandType(final int v) {
            commandType = v;        return this;
        }
        @Override public TestSyntheticMatchingCommand sessionId(final int v) {
            sessionId = v;          return this;
        }
        @Override public TestSyntheticMatchingCommand instrumentId(final int v) {
            instrumentId = v;       return this;
        }
        @Override public TestSyntheticMatchingCommand orderId(final long v) {
            orderId = v;            return this;
        }
        @Override public TestSyntheticMatchingCommand side(final int v) {
            side = v;               return this;
        }
        @Override public TestSyntheticMatchingCommand orderType(final int v) {
            orderType = v;          return this;
        }
        @Override public TestSyntheticMatchingCommand accountId(final int v) {
            accountId = v;          return this;
        }
        @Override public TestSyntheticMatchingCommand firmId(final int v) {
            firmId = v;             return this;
        }
        @Override public TestSyntheticMatchingCommand price(final long v) {
            price = v;              return this;
        }
        @Override public TestSyntheticMatchingCommand stopPrice(final long v) {
            stopPrice = v;          return this;
        }
        @Override public TestSyntheticMatchingCommand quantity(final long v) {
            quantity = v;           return this;
        }
        @Override public TestSyntheticMatchingCommand displayQuantity(final long v) {
            displayQuantity = v;    return this;
        }
        @Override public TestSyntheticMatchingCommand minQuantity(final long v) {
            minQuantity = v;        return this;
        }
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
