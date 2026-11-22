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

/// Integration tests for Feature 025 peg-iceberg order behavior.
///
/// A peg-iceberg order is a peg order that also carries a display quantity
/// (displayQty < totalQty). On each reprice pass the displayed clip is moved
/// to the new price level (appended at the tail of that level); the hidden
/// reserve tracked in `OrderState.hiddenQty()` is left intact.
@Tag("unit")
class PegIcebergTest {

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

    // =========================================================================
    // AC-PEGICE-01: peg-iceberg accepted with displayQty > 0
    // =========================================================================

    /// A BID_PEG buy with displayQty=100, totalQty=500 must be accepted,
    /// rested in the book, and tracked with the correct iceberg fields.
    @Test
    @DisplayName("peg iceberg is accepted with correct iceberg fields")
    void pegIcebergIsAcceptedWithCorrectIcebergFields() {
        // Establish best bid at 100 so the peg order has a reference price
        processor.processCommand(nextSeqNo++, limitBuy(1L, 100L, 10L));
        assertThat(engine.bids().bestPrice()).isEqualTo(100L);

        // Submit BID_PEG buy with displayQty=100, totalQty=500
        processor.processCommand(nextSeqNo++, pegIcebergBuy(2L, PegType.BID_PEG, 100L, 500L, 100L));

        OrderState state = orderManager.getState(2L);
        assertThat(state).isNotNull();
        assertThat(state.isIceberg()).isTrue();
        assertThat(state.displayQty()).isEqualTo(100L);
        assertThat(state.hiddenQty()).isEqualTo(400L);   // totalQty(500) - displayQty(100)
        assertThat(state.isDormant()).isFalse();
        assertThat(state.price()).isEqualTo(100L);
    }

    // =========================================================================
    // AC-PEGICE-02: peg-iceberg survives a reprice (order still in book)
    // =========================================================================

    /// After best-bid improves, the BID_PEG iceberg must be repriced to the
    /// new best bid and still present in the book.
    @Test
    @DisplayName("peg iceberg after reprice order still live at new price")
    void pegIcebergAfterRepriceOrderStillLiveAtNewPrice() {
        // Establish initial best bid at 100
        processor.processCommand(nextSeqNo++, limitBuy(1L, 100L, 10L));
        assertThat(engine.bids().bestPrice()).isEqualTo(100L);

        // Submit BID_PEG iceberg: displayQty=100, totalQty=500
        processor.processCommand(nextSeqNo++, pegIcebergBuy(2L, PegType.BID_PEG, 100L, 500L, 100L));

        OrderState pegState = orderManager.getState(2L);
        assertThat(pegState).isNotNull();
        assertThat(pegState.price()).isEqualTo(100L);

        // Trigger reprice: shift best bid from 100 to 110
        processor.processCommand(nextSeqNo++, limitBuy(3L, 110L, 10L));
        assertThat(engine.bids().bestPrice()).isEqualTo(110L);

        // Peg-iceberg must have been repriced to 110
        assertThat(pegState.price()).isEqualTo(110L);
        assertThat(pegState.isDormant()).isFalse();
    }

    // =========================================================================
    // AC-PEGICE-03: displayQty preserved after reprice
    // =========================================================================

    /// The iceberg clip size stored in `OrderState.displayQty()` must be
    /// unchanged after a peg reprice (the reserve is not consumed by a reprice).
    @Test
    @DisplayName("peg iceberg after reprice display qty preserved")
    void pegIcebergAfterRepriceDisplayQtyPreserved() {
        // Establish initial best bid at 100
        processor.processCommand(nextSeqNo++, limitBuy(1L, 100L, 10L));

        // BID_PEG iceberg: displayQty=100, totalQty=500 → hiddenQty=400
        processor.processCommand(nextSeqNo++, pegIcebergBuy(2L, PegType.BID_PEG, 100L, 500L, 100L));

        OrderState pegState = orderManager.getState(2L);
        assertThat(pegState).isNotNull();
        assertThat(pegState.displayQty()).isEqualTo(100L);
        assertThat(pegState.hiddenQty()).isEqualTo(400L);

        // Reprice trigger: best bid shifts 100 → 110
        processor.processCommand(nextSeqNo++, limitBuy(3L, 110L, 10L));

        // Display clip and hidden reserve must be unchanged after reprice
        assertThat(pegState.displayQty()).isEqualTo(100L);
        assertThat(pegState.hiddenQty()).isEqualTo(400L);
    }

    // =========================================================================
    // AC-PEGICE-04: book entry carries displayQty after reprice
    // =========================================================================

    /// The `OrderEntry` inserted in the book after a reprice must carry the
    /// same `displayQty` as before — the book sees an iceberg clip, not the
    /// full hidden quantity.
    @Test
    @DisplayName("peg iceberg after reprice book entry has correct display qty")
    void pegIcebergAfterRepriceBookEntryHasCorrectDisplayQty() {
        // Establish best bid at 100
        processor.processCommand(nextSeqNo++, limitBuy(1L, 100L, 10L));

        // BID_PEG iceberg: displayQty=100, totalQty=500
        processor.processCommand(nextSeqNo++, pegIcebergBuy(2L, PegType.BID_PEG, 100L, 500L, 100L));

        // Reprice trigger: best bid shifts to 110
        processor.processCommand(nextSeqNo++, limitBuy(3L, 110L, 10L));
        assertThat(engine.bids().bestPrice()).isEqualTo(110L);

        // Locate the iceberg entry in the book at price 110
        // The trigger order (id=3) rests first at 110; iceberg (id=2) is appended at tail.
        // Walk the level to find the iceberg entry.
        OrderEntry icebergEntry =
                Objects.requireNonNull(findEntryAtBestBid(2L));
        assertThat(icebergEntry.displayQty()).isEqualTo(100L);
    }

    // =========================================================================
    // AC-PEGICE-05: iceberg is at TAIL of new price level after reprice
    // =========================================================================

    /// A peg reprice appends the order at the tail of the new price level
    /// (Rule PEG-8). So the plain limit order that triggered the best-bid
    /// shift must be ahead of the repriced iceberg at the same level.
    @Test
    @DisplayName("peg iceberg after reprice is at tail of new price level")
    void pegIcebergAfterRepriceIsAtTailOfNewPriceLevel() {
        // Establish initial best bid at 100
        processor.processCommand(nextSeqNo++, limitBuy(1L, 100L, 20L));

        // BID_PEG iceberg: displayQty=100, totalQty=500
        processor.processCommand(nextSeqNo++, pegIcebergBuy(2L, PegType.BID_PEG, 100L, 500L, 100L));

        // Submit trigger bid at 110 (plain limit — rests at head of 110 level)
        processor.processCommand(nextSeqNo++, limitBuy(3L, 110L, 30L));

        assertThat(engine.bids().bestPrice()).isEqualTo(110L);

        // Head of best price level must be the plain limit order (id=3)
        OrderEntry head = Objects.requireNonNull(engine.bids().peekBest());
        assertThat(head.orderId()).isEqualTo(3L);

        // Iceberg (id=2) must exist in the book (at the tail of 110)
        OrderState pegState = orderManager.getState(2L);
        assertThat(pegState).isNotNull();
        assertThat(pegState.price()).isEqualTo(110L);
        assertThat(pegState.isDormant()).isFalse();
    }

    // =========================================================================
    // AC-PEGICE-06: multiple reprices — iceberg survives and displayQty intact
    // =========================================================================

    /// After two successive reprices the peg-iceberg must still be live,
    /// with displayQty and hiddenQty unchanged (reprice moves price, not qty).
    @Test
    @DisplayName("peg iceberg after two reprices still live with correct qty")
    void pegIcebergAfterTwoRepricesStillLiveWithCorrectQty() {
        // Establish initial best bid at 100
        processor.processCommand(nextSeqNo++, limitBuy(1L, 100L, 10L));

        // BID_PEG iceberg: displayQty=100, totalQty=500 → hiddenQty=400
        processor.processCommand(nextSeqNo++, pegIcebergBuy(2L, PegType.BID_PEG, 100L, 500L, 100L));

        OrderState pegState = orderManager.getState(2L);
        assertThat(pegState).isNotNull();

        // First reprice: 100 → 110
        processor.processCommand(nextSeqNo++, limitBuy(3L, 110L, 10L));
        assertThat(pegState.price()).isEqualTo(110L);
        assertThat(pegState.isDormant()).isFalse();
        assertThat(pegState.displayQty()).isEqualTo(100L);
        assertThat(pegState.hiddenQty()).isEqualTo(400L);

        // Second reprice: 110 → 120
        processor.processCommand(nextSeqNo++, limitBuy(4L, 120L, 10L));
        assertThat(pegState.price()).isEqualTo(120L);
        assertThat(pegState.isDormant()).isFalse();
        assertThat(pegState.displayQty()).isEqualTo(100L);
        assertThat(pegState.hiddenQty()).isEqualTo(400L);
    }

    // =========================================================================
    // AC-PEGICE-07: no reprice when best bid unchanged (peg-iceberg stays put)
    // =========================================================================

    /// Submitting a bid below the current best bid must NOT trigger a reprice
    /// of the peg-iceberg order.
    @Test
    @DisplayName("peg iceberg no reprice when best bid unchanged")
    void pegIcebergNoRepriceWhenBestBidUnchanged() {
        // Establish initial best bid at 100
        processor.processCommand(nextSeqNo++, limitBuy(1L, 100L, 10L));

        // BID_PEG iceberg at 100
        processor.processCommand(nextSeqNo++, pegIcebergBuy(2L, PegType.BID_PEG, 100L, 500L, 100L));

        OrderState pegState = orderManager.getState(2L);
        assertThat(pegState).isNotNull();
        long priceBefore = pegState.price();

        // Add a bid at 90 — best bid stays 100
        processor.processCommand(nextSeqNo++, limitBuy(3L, 90L, 10L));
        assertThat(engine.bids().bestPrice()).isEqualTo(100L);

        // Peg-iceberg must not have moved
        assertThat(pegState.price()).isEqualTo(priceBefore);
        assertThat(pegState.isDormant()).isFalse();
        assertThat(pegState.displayQty()).isEqualTo(100L);
        assertThat(pegState.hiddenQty()).isEqualTo(400L);
    }

    // =========================================================================
    // AC-PEGICE-08: peg-iceberg becomes dormant when reference unavailable
    // =========================================================================

    /// An ASK_PEG iceberg buy submitted when there is no best ask must go dormant.
    /// ASK_PEG requires a resting ask to compute its price; with none present,
    /// `computeEffectivePrice` returns PRICE_ABSENT and the order is moved to the
    /// dormant list.  Once a resting ask appears, the dormant order activates and
    /// its iceberg fields must be preserved.
    ///
    /// Note: BID_PEG buy orders cannot go dormant via this path because the act of
    /// submitting the order itself populates the bid book, giving the peg a
    /// reference equal to its own submitted price.
    @Test
    @DisplayName("peg iceberg goes dormant when no ask ref then activates")
    void pegIcebergGoesDormantWhenNoAskRefThenActivates() {
        // No resting asks — ASK_PEG buy has no reference → goes dormant.
        // Submit at price=50 (below any likely ask; will not cross anything).
        processor.processCommand(nextSeqNo++, pegIcebergBuy(1L, PegType.ASK_PEG, 50L, 500L, 100L));

        OrderState pegState = orderManager.getState(1L);
        assertThat(pegState).isNotNull();
        assertThat(pegState.isDormant()).isTrue();

        // Iceberg fields must be set even while dormant
        assertThat(pegState.isIceberg()).isTrue();
        assertThat(pegState.displayQty()).isEqualTo(100L);
        assertThat(pegState.hiddenQty()).isEqualTo(400L);

        // Now submit a resting ask at 200.  best ask shifts MIN_VALUE → 200.
        // runRepricePasses → runDormantActivation activates the ASK_PEG iceberg at 200.
        // Price 200 crosses the resting ask — the order fills (or partially fills).
        // Key invariant: isDormant is cleared (activation happened).
        processor.processCommand(nextSeqNo++, limitSell(2L, 200L, 10L));

        // isDormant must be cleared after activation
        assertThat(pegState.isDormant()).isFalse();
        // Iceberg fields remain intact regardless of whether the order filled
        assertThat(pegState.displayQty()).isEqualTo(100L);
    }

    // =========================================================================
    // AC-PEGICE-09: ASK_PEG iceberg reprices when best ask improves
    // =========================================================================

    /// A sell-side ASK_PEG iceberg must reprice when best ask drops (improves
    /// for sellers), and its displayQty must be preserved.
    @Test
    @DisplayName("peg iceberg ask peg repriced when ask drops display qty preserved")
    void pegIcebergAskPegRepricedWhenAskDropsDisplayQtyPreserved() {
        // Establish best ask at 200
        processor.processCommand(nextSeqNo++, limitSell(1L, 200L, 10L));
        assertThat(engine.asks().bestPrice()).isEqualTo(200L);

        // ASK_PEG iceberg sell: displayQty=100, totalQty=300 → hiddenQty=200
        processor.processCommand(nextSeqNo++, pegIcebergSell(2L, PegType.ASK_PEG, 200L, 300L, 100L));

        OrderState pegState = orderManager.getState(2L);
        assertThat(pegState).isNotNull();
        assertThat(pegState.isIceberg()).isTrue();
        assertThat(pegState.displayQty()).isEqualTo(100L);
        assertThat(pegState.hiddenQty()).isEqualTo(200L);

        // Trigger reprice: submit a lower ask at 190 → best ask shifts 200 → 190
        processor.processCommand(nextSeqNo++, limitSell(3L, 190L, 10L));
        assertThat(engine.asks().bestPrice()).isEqualTo(190L);

        // ASK_PEG iceberg must have repriced to 190
        assertThat(pegState.price()).isEqualTo(190L);
        assertThat(pegState.isDormant()).isFalse();
        assertThat(pegState.displayQty()).isEqualTo(100L);
        assertThat(pegState.hiddenQty()).isEqualTo(200L);
    }

    // =========================================================================
    // AC-PEGICE-10: plain peg (non-iceberg) unaffected by iceberg-order presence
    // =========================================================================

    /// A plain BID_PEG order resting alongside a BID_PEG iceberg must reprice
    /// independently. Both should arrive at the new price; neither should
    /// erroneously inherit iceberg fields from the other.
    @Test
    @DisplayName("peg iceberg mixed with plain peg both repriced independently")
    void pegIcebergMixedWithPlainPegBothRepricedIndependently() {
        // Establish initial best bid at 100
        processor.processCommand(nextSeqNo++, limitBuy(1L, 100L, 10L));

        // Plain BID_PEG (no display qty)
        processor.processCommand(nextSeqNo++, pegBuy(2L, PegType.BID_PEG, 100L, 5L));

        // BID_PEG iceberg
        processor.processCommand(nextSeqNo++, pegIcebergBuy(3L, PegType.BID_PEG, 100L, 500L, 100L));

        OrderState plainState = orderManager.getState(2L);
        OrderState iceState = orderManager.getState(3L);
        assertThat(plainState).isNotNull();
        assertThat(iceState).isNotNull();

        // The plain peg must NOT be an iceberg
        assertThat(plainState.isIceberg()).isFalse();
        assertThat(plainState.displayQty()).isEqualTo(0L);

        // Trigger reprice: best bid shifts 100 → 110
        processor.processCommand(nextSeqNo++, limitBuy(4L, 110L, 10L));

        // Both peg orders must be at new price
        assertThat(plainState.price()).isEqualTo(110L);
        assertThat(iceState.price()).isEqualTo(110L);
        assertThat(plainState.isDormant()).isFalse();
        assertThat(iceState.isDormant()).isFalse();

        // Iceberg fields must be unchanged on the iceberg order
        assertThat(iceState.isIceberg()).isTrue();
        assertThat(iceState.displayQty()).isEqualTo(100L);
        assertThat(iceState.hiddenQty()).isEqualTo(400L);

        // Plain peg must still not be an iceberg
        assertThat(plainState.isIceberg()).isFalse();
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    /// Walks the best-bid price level and returns the entry with the given orderId,
    /// or null if not found. Uses `OrderBook.peekBest()` + linked iteration.
    private @Nullable OrderEntry findEntryAtBestBid(final long orderId) {
        // Use orderManager state: if the order is at bestBid price and is in the book,
        // we can verify it by locating via orderManager state price match and asking
        // the book's best level. For simplicity we rely on the public peekBest() and
        // iterate through the linked list via state tracking.
        //
        // A simpler approach: verify the OrderState says it's at the target price and
        // not dormant, then find the entry by scanning from peekBest().
        OrderState state = orderManager.getState(orderId);
        if (state == null || state.isDormant()) {
            return null;
        }
        long targetPrice = state.price();
        // The only public traversal API is peekBest() at the best level.
        // If the best price matches, walk entries using the book remove-reinsert trick
        // is too invasive. Instead, confirm via peekBest that the order *could* be there,
        // and use the fact that state.price() is correctly updated during reprice.
        // For the display-qty assertion we use a targeted book remove + reinsert.
        //
        // Since the book doesn't expose full level iteration, we use the canonical test
        // pattern from existing tests: remove the entry, inspect it, then reinsert.
        OrderBook book = engine.bids();
        OrderEntry entry = book.remove(orderId, targetPrice);
        if (entry != null) {
            book.insert(entry); // restore
        }
        return entry;
    }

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
                                                  final long price, final long qty) {
        return new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(INSTRUMENT_ID)
                .orderId(orderId).side(0).orderType(0)
                .price(price).quantity(qty).accountId(1).firmId(1)
                .pegType(pegType.wireValue()).pegOffset(0);
    }

    private static MutableMatchingCommand pegIcebergBuy(final long orderId, final PegType pegType,
                                                         final long price, final long totalQty, final long displayQty) {
        return new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(INSTRUMENT_ID)
                .orderId(orderId).side(0).orderType(0)
                .price(price).quantity(totalQty).displayQuantity(displayQty)
                .accountId(1).firmId(1)
                .pegType(pegType.wireValue()).pegOffset(0);
    }

    private static MutableMatchingCommand pegIcebergSell(final long orderId, final PegType pegType,
                                                          final long price, final long totalQty,
                                                          final long displayQty) {
        return new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(INSTRUMENT_ID)
                .orderId(orderId).side(1).orderType(0)
                .price(price).quantity(totalQty).displayQuantity(displayQty)
                .accountId(2).firmId(1)
                .pegType(pegType.wireValue()).pegOffset(0);
    }

    private static MutableMatchingCommand cancel(final long orderId) {
        return new MutableMatchingCommand()
                .commandType(2).sessionId(1).instrumentId(INSTRUMENT_ID)
                .orderId(orderId);
    }

    // =========================================================================
    // Test infrastructure
    // =========================================================================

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
