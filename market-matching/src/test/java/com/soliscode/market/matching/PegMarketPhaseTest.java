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

import com.soliscode.market.api.CommandType;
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

/// Integration tests for Feature 025 peg order behaviour during non-continuous
/// trading phases with `nonContPhaseAction = HOLD_DORMANT`.
///
/// HOLD_DORMANT rules (applyPhaseToDormant):
///  - On any transition away from CONTINUOUS, all resting peg orders move
///    to the dormant list and are removed from the book.
///  - On return to CONTINUOUS, dormant orders are re-activated (runDormantActivation)
///    at the then-current effective price; orders whose reference is still absent
///    remain dormant.
///
/// Note on REJECT mode: `NonContPhaseAction.REJECT` is a pre-trade validation
/// concern enforced at the session layer (PreTradeValidator), not inside
/// `InstrumentProcessor`. `applyPhaseToDormant` only branches on HOLD_DORMANT;
/// REJECT orders are handled upstream before they reach the matching engine.
/// Tests in this class therefore cover only the HOLD_DORMANT path; the REJECT
/// path is explicitly documented as a session-layer concern.
@Tag("unit")
class PegMarketPhaseTest {

    private static final int INSTRUMENT_ID = 1;
    private static final long TICK_SIZE    = 1L;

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
                null,    // no market data transport
                null,    // LeaseManager null = always held
                new TestSyntheticMatchingCommand(),
                null,
                null);

        // All peg types enabled; HOLD_DORMANT on non-continuous phase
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
    // Phase transition CONTINUOUS → non-continuous: resting pegs go dormant
    // -------------------------------------------------------------------------

    /// Resting BID_PEG buy is active during CONTINUOUS. Transitioning to
    /// INTRADAY_AUCTION triggers applyPhaseToDormant(INTRADAY_AUCTION), which
    /// moves all resting peg orders to dormant and removes them from the book.
    @Test
    @DisplayName("hold dormant resting bid peg moves dormant on phase change from continuous")
    void holdDormantRestingBidPegMovesDormantOnPhaseChangeFromContinuous() {
        // Establish best bid at 100 so BID_PEG has a reference
        processor.processCommand(nextSeqNo++, limitBuy(1L, 100L, 20L));

        // BID_PEG buy rests in the book at 100
        processor.processCommand(nextSeqNo++, pegBuy(2L, PegType.BID_PEG, 100L, 0, 5L));

        OrderState pegState = orderManager.getState(2L);
        assertThat(pegState).isNotNull();
        assertThat(pegState.isDormant()).isFalse();
        assertThat(pegState.price()).isEqualTo(100L);

        // Transition to INTRADAY_AUCTION — peg must move to dormant
        processor.processCommand(nextSeqNo++, stateTransitionTo(TradingState.INTRADAY_AUCTION));

        assertThat(stateStore.getState()).isEqualTo(TradingState.INTRADAY_AUCTION);
        assertThat(pegState.isDormant()).isTrue();
    }

    /// Resting ASK_PEG sell is active during CONTINUOUS. Transitioning to
    /// HALTED triggers applyPhaseToDormant(HALTED).
    @Test
    @DisplayName("hold dormant resting ask peg moves dormant on phase change to halted")
    void holdDormantRestingAskPegMovesDormantOnPhaseChangeToHalted() {
        // Establish best ask at 200
        processor.processCommand(nextSeqNo++, limitSell(1L, 200L, 20L));

        // ASK_PEG sell rests at 200
        processor.processCommand(nextSeqNo++, pegSell(2L, PegType.ASK_PEG, 200L, 0, 5L));

        OrderState pegState = orderManager.getState(2L);
        assertThat(pegState).isNotNull();
        assertThat(pegState.isDormant()).isFalse();

        // Transition to HALTED
        processor.processCommand(nextSeqNo++, stateTransitionTo(TradingState.HALTED));

        assertThat(stateStore.getState()).isEqualTo(TradingState.HALTED);
        assertThat(pegState.isDormant()).isTrue();
    }

    /// Multiple resting peg orders (BID_PEG and ASK_PEG) should all be moved to
    /// dormant when the phase changes away from CONTINUOUS.
    @Test
    @DisplayName("hold dormant multiple peg types all move dormant on phase change")
    void holdDormantMultiplePegTypesAllMoveDormantOnPhaseChange() {
        // Establish bid and ask
        processor.processCommand(nextSeqNo++, limitBuy(1L, 100L, 20L));
        processor.processCommand(nextSeqNo++, limitSell(2L, 200L, 20L));

        // Submit BID_PEG buy and ASK_PEG sell
        processor.processCommand(nextSeqNo++, pegBuy(3L, PegType.BID_PEG, 100L, 0, 5L));
        processor.processCommand(nextSeqNo++, pegSell(4L, PegType.ASK_PEG, 200L, 0, 5L));

        OrderState bidPegState = orderManager.getState(3L);
        OrderState askPegState = orderManager.getState(4L);
        assertThat(bidPegState).isNotNull();
        assertThat(askPegState).isNotNull();
        assertThat(bidPegState.isDormant()).isFalse();
        assertThat(askPegState.isDormant()).isFalse();

        // Phase change to PRE_CLOSE
        processor.processCommand(nextSeqNo++, stateTransitionTo(TradingState.PRE_CLOSE));

        assertThat(bidPegState.isDormant()).isTrue();
        assertThat(askPegState.isDormant()).isTrue();
    }

    // -------------------------------------------------------------------------
    // Phase transition back to CONTINUOUS: dormant pegs re-activate
    // -------------------------------------------------------------------------

    /// A BID_PEG order that went dormant on a phase transition is re-activated
    /// when the phase returns to CONTINUOUS (applyPhaseToDormant → runDormantActivation).
    /// The order re-enters the book at the effective price using the then-current bestBid.
    @Test
    @DisplayName("hold dormant bid peg reactivates on return to continuous")
    void holdDormantBidPegReactivatesOnReturnToContinuous() {
        // Establish best bid at 100
        processor.processCommand(nextSeqNo++, limitBuy(1L, 100L, 20L));

        // BID_PEG rests at 100
        processor.processCommand(nextSeqNo++, pegBuy(2L, PegType.BID_PEG, 100L, 0, 5L));

        OrderState pegState = orderManager.getState(2L);
        assertThat(pegState).isNotNull();

        // Go non-continuous
        processor.processCommand(nextSeqNo++, stateTransitionTo(TradingState.SUSPENDED));
        assertThat(pegState.isDormant()).isTrue();

        // Return to CONTINUOUS — peg should re-activate at current bestBid=100
        processor.processCommand(nextSeqNo++, stateTransitionTo(TradingState.CONTINUOUS));

        assertThat(stateStore.getState()).isEqualTo(TradingState.CONTINUOUS);
        assertThat(pegState.isDormant()).isFalse();
        assertThat(pegState.price()).isEqualTo(100L);
        // Verify the order is back in the bid book
        assertThat(engine.bids().bestPrice()).isEqualTo(100L);
    }

    /// An ASK_PEG sell that went dormant on phase change re-activates on return
    /// to CONTINUOUS. The re-activation uses the current bestAsk.
    @Test
    @DisplayName("hold dormant ask peg reactivates on return to continuous")
    void holdDormantAskPegReactivatesOnReturnToContinuous() {
        // Establish best ask at 200
        processor.processCommand(nextSeqNo++, limitSell(1L, 200L, 20L));

        // ASK_PEG sell rests at 200
        processor.processCommand(nextSeqNo++, pegSell(2L, PegType.ASK_PEG, 200L, 0, 5L));

        OrderState pegState = orderManager.getState(2L);
        assertThat(pegState).isNotNull();

        // Go non-continuous
        processor.processCommand(nextSeqNo++, stateTransitionTo(TradingState.HALTED));
        assertThat(pegState.isDormant()).isTrue();

        // Return to CONTINUOUS
        processor.processCommand(nextSeqNo++, stateTransitionTo(TradingState.CONTINUOUS));

        assertThat(pegState.isDormant()).isFalse();
        assertThat(pegState.price()).isEqualTo(200L);
        assertThat(engine.asks().bestPrice()).isEqualTo(200L);
    }

    /// Both BID_PEG and ASK_PEG orders that went dormant on a phase change both
    /// re-activate when the phase returns to CONTINUOUS.
    @Test
    @DisplayName("hold dormant multiple peg orders all reactivate on return to continuous")
    void holdDormantMultiplePegOrdersAllReactivateOnReturnToContinuous() {
        // Establish bid and ask
        processor.processCommand(nextSeqNo++, limitBuy(1L, 100L, 20L));
        processor.processCommand(nextSeqNo++, limitSell(2L, 200L, 20L));

        // Submit two peg orders
        processor.processCommand(nextSeqNo++, pegBuy(3L, PegType.BID_PEG, 100L, 0, 5L));
        processor.processCommand(nextSeqNo++, pegSell(4L, PegType.ASK_PEG, 200L, 0, 5L));

        OrderState bidPeg = orderManager.getState(3L);
        OrderState askPeg = orderManager.getState(4L);
        assertThat(bidPeg).isNotNull();
        assertThat(askPeg).isNotNull();

        // Non-continuous phase. (An intraday auction: one that leads back to CONTINUOUS. It used
        // to be PRE_CLOSE, which does not; that return was only ever half-applied. T-0244.)
        processor.processCommand(nextSeqNo++, stateTransitionTo(TradingState.INTRADAY_AUCTION));
        assertThat(bidPeg.isDormant()).isTrue();
        assertThat(askPeg.isDormant()).isTrue();

        // Return to CONTINUOUS
        processor.processCommand(nextSeqNo++, stateTransitionTo(TradingState.CONTINUOUS));

        assertThat(bidPeg.isDormant()).isFalse();
        assertThat(askPeg.isDormant()).isFalse();
        assertThat(bidPeg.price()).isEqualTo(100L);
        assertThat(askPeg.price()).isEqualTo(200L);
    }

    // -------------------------------------------------------------------------
    // MID_PEG: dormant when reference vanishes on phase return
    // -------------------------------------------------------------------------

    /// A MID_PEG buy that was dormant (phase change) stays dormant on return to
    /// CONTINUOUS if the ask has been cancelled (reference absent again).
    @Test
    @DisplayName("hold dormant mid peg remains dormant on return to continuous if ask gone")
    void holdDormantMidPegRemainsDormantOnReturnToContinuousIfAskGone() {
        // Establish bid=100, ask=200
        processor.processCommand(nextSeqNo++, limitBuy(1L, 100L, 20L));
        processor.processCommand(nextSeqNo++, limitSell(2L, 200L, 20L));

        // MID_PEG buy rests at midpoint = 150
        processor.processCommand(nextSeqNo++, pegBuy(3L, PegType.MID_PEG, 50L, 0, 5L));

        OrderState pegState = orderManager.getState(3L);
        assertThat(pegState).isNotNull();
        assertThat(pegState.isDormant()).isFalse();

        // Phase change to non-continuous — peg goes dormant
        processor.processCommand(nextSeqNo++, stateTransitionTo(TradingState.SUSPENDED));
        assertThat(pegState.isDormant()).isTrue();

        // Cancel the ask while in suspended phase — now only bid present
        processor.processCommand(nextSeqNo++, cancel(2L));
        assertThat(engine.asks().bestPrice()).isEqualTo(Long.MIN_VALUE);

        // Return to CONTINUOUS: MID_PEG needs both bid AND ask.
        // Ask is gone → computeEffectivePrice returns PRICE_ABSENT → stays dormant.
        processor.processCommand(nextSeqNo++, stateTransitionTo(TradingState.CONTINUOUS));

        assertThat(stateStore.getState()).isEqualTo(TradingState.CONTINUOUS);
        assertThat(pegState.isDormant()).isTrue();
    }

    // -------------------------------------------------------------------------
    // Non-peg orders are not affected by phase transitions
    // -------------------------------------------------------------------------

    /// A plain limit order (no peg type) resting in the book during a phase
    /// transition should NOT be moved to dormant. applyPhaseToDormant only
    /// iterates the pegIndex, not the full book.
    @Test
    @DisplayName("phase change does not affect plain limit orders")
    void phaseChangeDoesNotAffectPlainLimitOrders() {
        // Submit a plain limit buy
        processor.processCommand(nextSeqNo++, limitBuy(1L, 100L, 10L));
        assertThat(orderManager.liveOrderCount()).isEqualTo(1);
        assertThat(engine.bids().bestPrice()).isEqualTo(100L);

        // Phase change
        processor.processCommand(nextSeqNo++, stateTransitionTo(TradingState.HALTED));

        // Plain order still in book; not dormant
        OrderState state = orderManager.getState(1L);
        assertThat(state).isNotNull();
        assertThat(state.isDormant()).isFalse();
        // The plain limit order remains in the bid book
        assertThat(engine.bids().bestPrice()).isEqualTo(100L);
    }

    // -------------------------------------------------------------------------
    // Peg submitted during non-continuous phase: ACCEPT_AND_HOLD behaviour
    // -------------------------------------------------------------------------

    /// When a peg order is submitted while the instrument is HALTED (non-continuous),
    /// `InstrumentProcessor` rejects NEW_ORDER because isBookFrozen() is true.
    /// The peg order is rejected outright; it does not enter dormant.
    /// This test documents the interaction between the book-frozen guard and peg logic.
    @Test
    @DisplayName("peg order rejected by book frozen guard when instrument is halted")
    void pegOrderRejectedByBookFrozenGuardWhenInstrumentIsHalted() {
        // Halt the instrument
        processor.processCommand(nextSeqNo++, stateTransitionTo(TradingState.HALTED));
        assertThat(stateStore.isBookFrozen()).isTrue();

        // Attempt to submit a BID_PEG buy — should be rejected by the book-frozen guard
        processor.processCommand(nextSeqNo++, pegBuy(1L, PegType.BID_PEG, 100L, 0, 5L));

        // OrderState will be null because OrderManager never got to process it
        OrderState pegState = orderManager.getState(1L);
        assertThat(pegState).isNull();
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

    private static MutableMatchingCommand stateTransitionTo(final TradingState target) {
        return new MutableMatchingCommand()
                .commandType(CommandType.STATE_TRANSITION.wireValue())
                .instrumentId(INSTRUMENT_ID)
                .quantity(target.ordinal());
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
