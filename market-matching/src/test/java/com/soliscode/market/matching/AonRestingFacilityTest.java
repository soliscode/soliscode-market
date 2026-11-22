/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.features.ExecInstFlags;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;

/// Unit tests for the All-Or-None resting facility (T-0044).
///
/// Covers:
/// - AON-DAY rests when book has insufficient liquidity (off-ladder; not visible
///   in the order book).
/// - AON-DAY lights up on contra-side liquidity and fills in a single sweep.
/// - AON-IOC / AON-MARKET cancel immediately when full fill is not available.
/// - AON-FOK behaves as plain FOK (FOK pre-check fires before AON gate).
/// - AON respects SMP (predicate uses `computeFillableQty`).
/// - AON respects limit price (resting AON only fills at acceptable price).
/// - FIFO priority among multiple resting AONs.
/// - Cancel of a resting AON removes it from the facility cleanly.
@Tag("unit")
class AonRestingFacilityTest {

    private static final int MAX_ORDERS = 64;

    private OrderEntryPool entryPool;
    private OrderStatePool statePool;
    private StopList stopList;
    private OrderManager orderManager;
    private ClobMatchingEngine engine;
    private TestSyntheticMatchingCommand syntheticCommand;

    @BeforeEach
    void setUp() {
        entryPool = new OrderEntryPool(MAX_ORDERS);
        statePool = new OrderStatePool(MAX_ORDERS);
        StopEntryPool stopEntryPool = new StopEntryPool(MAX_ORDERS);
        ArrayDequePool<StopEntry> stopDequePool = new ArrayDequePool<>(16, 8);
        stopList = new StopList(64, MAX_ORDERS, stopEntryPool, stopDequePool, 8);
        orderManager = new OrderManager(MAX_ORDERS, statePool, stopList);

        ArrayDequePool<OrderEntry> dequePool = new ArrayDequePool<>(64, 8);
        engine = new ClobMatchingEngine(
                64, 8,
                CancelReplacePriority.PRESERVE_ON_DECREASE,
                IcebergPriorityMode.DISPLAY_FIRST,
                IcebergDisplayChangePriority.RESET,
                IcebergHiddenChangePriority.PRESERVE,
                SelfMatchPrevention.CANCEL_AGGRESSIVE,
                SelfMatchPreventionKey.ACCOUNT,
                MarketOrderNoLiquidity.CANCEL,
                MarketOrderPriceProtection.NONE, 0,
                CollarReference.LAST_TRADE,
                entryPool, dequePool);
        engine.setOrderManager(orderManager);
        syntheticCommand = new TestSyntheticMatchingCommand();
    }

    /// AC-AON-01 — AON-DAY against empty book parks off-ladder.
    @Test
    @DisplayName("aon day empty book parks off ladder")
    void aonDayEmptyBookParksOffLadder() {
        MutableMatchingCommand aon = aonBuy(1L, 10000L, 100L, /*tif=*/0);

        List<MatchingEvent> events = List.copyOf(orderManager.process(aon, engine));

        // Only a New ack — no fills, no Cancelled
        assertThat(events).hasSize(1);
        assertThat(events.get(0).execType()).isEqualTo(ExecType.NEW.wireValue());
        assertThat(orderManager.aonRestingCount()).isEqualTo(1);
        // Book is empty — AON does NOT enter the displayed ladder
        assertThat(engine.bids().isEmpty()).isTrue();
        OrderState state = orderManager.getState(1L);
        assertThat(state).isNotNull();
        assertThat(state.aonResting()).isTrue();
        assertThat(state.leavesQty()).isEqualTo(100L);
    }

    /// AC-AON-02 — Resting AON lights up when contra-side liquidity arrives in
    /// sufficient size; fills in a single sweep and emits a terminal FILL.
    @Test
    @DisplayName("aon day partial then full fills on followup contra")
    void aonDayPartialThenFullFillsOnFollowupContra() {
        // Partial liquidity: 40 lots — not enough for the 100-lot AON
        orderManager.process(MatchingCommandFixtures.limitSell(10L, 10000L, 40L), engine);
        // AON BUY 100 @ 10000 — parks
        orderManager.process(aonBuy(1L, 10000L, 100L, 0), engine);
        assertThat(orderManager.aonRestingCount()).isEqualTo(1);

        // Top up contra: 60 more lots on sell side. Now the AON can sweep 100.
        List<MatchingEvent> events = new ArrayList<>();
        events.addAll(orderManager.process(
                MatchingCommandFixtures.limitSell(11L, 10000L, 60L), engine));
        // The new sell sits in the book; AON re-eval must happen separately
        // via the facility scan (driven by InstrumentProcessor in production).
        // Drive it directly here:
        orderManager.reEvaluateAonFacility(syntheticCommand, engine, events);

        // AON facility emptied
        assertThat(orderManager.aonRestingCount()).isEqualTo(0);
        // AON order state has been released (full fill terminal)
        assertThat(orderManager.getState(1L)).isNull();
        // Aggressor sees a terminal FILL with cumQty == 100
        long aonFillQty = events.stream()
                .filter(e -> e.orderId() == 1L
                        && (e.execType() == ExecType.FILL.wireValue()
                                || e.execType() == ExecType.PARTIAL_FILL.wireValue()))
                .mapToLong(MatchingEvent::fillQuantity)
                .sum();
        assertThat(aonFillQty).isEqualTo(100L);
    }

    /// AC-AON-03 — AON-IOC cannot rest; partial fill ability cancels the order
    /// outright (no New ack).
    @Test
    @DisplayName("aon ioc partial available cancels immediately")
    void aonIocPartialAvailableCancelsImmediately() {
        orderManager.process(MatchingCommandFixtures.limitSell(10L, 10000L, 40L), engine);

        List<MatchingEvent> events = List.copyOf(orderManager.process(
                aonBuyWithType(1L, 10000L, 100L, /*orderType=*/2 /*IOC*/), engine));

        // No fills; AON-IOC degrades to FOK-style reject
        boolean anyFill = events.stream().anyMatch(
                e -> e.orderId() == 1L
                        && (e.execType() == ExecType.FILL.wireValue()
                                || e.execType() == ExecType.PARTIAL_FILL.wireValue()));
        assertThat(anyFill).isFalse();
        assertThat(orderManager.aonRestingCount()).isEqualTo(0);
        assertThat(orderManager.getState(1L)).isNull();
        // Contra-side sell is unchanged
        assertThat(engine.asks().isEmpty()).isFalse();
    }

    /// AC-AON-04 — Sufficient liquidity at submission fills immediately without
    /// ever touching the facility.
    @Test
    @DisplayName("aon day sufficient liquidity fills on submission")
    void aonDaySufficientLiquidityFillsOnSubmission() {
        orderManager.process(MatchingCommandFixtures.limitSell(10L, 10000L, 100L), engine);

        List<MatchingEvent> events = List.copyOf(
                orderManager.process(aonBuy(1L, 10000L, 100L, 0), engine));

        long aonFillQty = events.stream()
                .filter(e -> e.orderId() == 1L
                        && (e.execType() == ExecType.FILL.wireValue()
                                || e.execType() == ExecType.PARTIAL_FILL.wireValue()))
                .mapToLong(MatchingEvent::fillQuantity)
                .sum();
        assertThat(aonFillQty).isEqualTo(100L);
        assertThat(orderManager.aonRestingCount()).isEqualTo(0);
    }

    /// AC-AON-05 — Cancel of a resting AON releases it from the facility and
    /// emits a Cancelled event with leaves=0.
    @Test
    @DisplayName("cancel resting aon empties facility")
    void cancelRestingAonEmptiesFacility() {
        orderManager.process(aonBuy(1L, 10000L, 100L, 0), engine);
        assertThat(orderManager.aonRestingCount()).isEqualTo(1);

        List<MatchingEvent> events = List.copyOf(orderManager.process(
                MatchingCommandFixtures.cancel(1L), engine));

        boolean cancelled = events.stream()
                .anyMatch(e -> e.orderId() == 1L && e.execType() == ExecType.CANCELLED.wireValue());
        assertThat(cancelled).isTrue();
        assertThat(orderManager.aonRestingCount()).isEqualTo(0);
        assertThat(orderManager.getState(1L)).isNull();
    }

    /// AC-AON-06 — Limit price is respected. AON BUY @ 10000 cannot fill against
    /// resting asks priced above 10000 even when the displayed size is sufficient.
    @Test
    @DisplayName("aon day limit price blocks match keeps resting")
    void aonDayLimitPriceBlocksMatchKeepsResting() {
        // Asks priced ABOVE the AON's limit — not crossable
        orderManager.process(MatchingCommandFixtures.limitSell(10L, 10100L, 100L), engine);
        orderManager.process(aonBuy(1L, 10000L, 100L, 0), engine);
        assertThat(orderManager.aonRestingCount()).isEqualTo(1);

        List<MatchingEvent> events = new ArrayList<>();
        orderManager.reEvaluateAonFacility(syntheticCommand, engine, events);

        // Still parked — limit price blocks the predicate
        assertThat(orderManager.aonRestingCount()).isEqualTo(1);
        assertThat(events).isEmpty();
    }

    /// AC-AON-07 — FIFO ordering. The oldest resting AON consumes new contra
    /// liquidity first, leaving the younger AON parked.
    @Test
    @DisplayName("multiple resting aon fifo order")
    void multipleRestingAonFifoOrder() {
        // Two resting AONs, both 100-lot at 10000
        orderManager.process(aonBuy(1L, 10000L, 100L, 0), engine);
        orderManager.process(aonBuy(2L, 10000L, 100L, 0), engine);
        assertThat(orderManager.aonRestingCount()).isEqualTo(2);

        // Add 100-lot ask — only enough for one AON
        List<MatchingEvent> events = new ArrayList<>();
        events.addAll(orderManager.process(MatchingCommandFixtures.limitSell(10L, 10000L, 100L), engine));
        orderManager.reEvaluateAonFacility(syntheticCommand, engine, events);

        // OrderId=1 (the older AON) wins
        long order1Fill = events.stream()
                .filter(e -> e.orderId() == 1L && e.execType() == ExecType.FILL.wireValue())
                .mapToLong(MatchingEvent::fillQuantity)
                .sum();
        long order2Fill = events.stream()
                .filter(e -> e.orderId() == 2L
                        && (e.execType() == ExecType.FILL.wireValue()
                                || e.execType() == ExecType.PARTIAL_FILL.wireValue()))
                .mapToLong(MatchingEvent::fillQuantity)
                .sum();
        assertThat(order1Fill).isEqualTo(100L);
        assertThat(order2Fill).isEqualTo(0L);
        // Only the younger AON remains
        assertThat(orderManager.aonRestingCount()).isEqualTo(1);
        assertThat(orderManager.getState(2L)).isNotNull();
    }

    /// AC-AON-08 — SMP blocks self-trade in the AON predicate. Resting contra
    /// order is from the same account; AON cannot consume it, so it stays parked.
    @Test
    @DisplayName("aon day smp blocks self trade keeps resting")
    void aonDaySmpBlocksSelfTradeKeepsResting() {
        // Resting sell from account 1
        MutableMatchingCommand sell = MatchingCommandFixtures.limitSell(10L, 10000L, 100L)
                .accountId(1).firmId(1);
        orderManager.process(sell, engine);

        // AON BUY from same account 1
        MutableMatchingCommand aon = aonBuy(1L, 10000L, 100L, 0)
                .accountId(1).firmId(1);
        List<MatchingEvent> events = List.copyOf(orderManager.process(aon, engine));

        // AON should rest — the predicate must skip the self-trade contra
        assertThat(orderManager.aonRestingCount()).isEqualTo(1);
        boolean anyFill = events.stream().anyMatch(
                e -> e.orderId() == 1L
                        && (e.execType() == ExecType.FILL.wireValue()
                                || e.execType() == ExecType.PARTIAL_FILL.wireValue()));
        assertThat(anyFill).isFalse();
    }

    // ---- helpers ----

    /// T-0147 regression — two resting AONs become fillable from ONE contra
    /// top-up. Events from the first AON's engine submission must still carry
    /// the first AON's orderId/quantities when the caller reads them after the
    /// whole re-evaluation pass (pre-T-0147, the second submission's
    /// reset-in-place engine pool overwrote them).
    @Test
    @DisplayName("multi aon re evaluation events from earlier submissions stay intact")
    void multiAonReEvaluationEventsFromEarlierSubmissionsStayIntact() {
        // 50 lots resting — not enough for either AON
        orderManager.process(MatchingCommandFixtures.limitSell(10L, 10000L, 50L), engine);
        // AON BUY #1: 100 lots — parks
        orderManager.process(aonBuy(1L, 10000L, 100L, 0), engine);
        // AON BUY #2: 80 lots — parks (FIFO behind #1)
        orderManager.process(aonBuy(2L, 10000L, 80L, 0), engine);
        assertThat(orderManager.aonRestingCount()).isEqualTo(2);

        // Top up contra with 200 lots: both AONs are now fillable
        // (#1 sweeps 100, #2 sweeps 80 — two separate engine submissions).
        List<MatchingEvent> events = new ArrayList<>();
        events.addAll(orderManager.process(
                MatchingCommandFixtures.limitSell(11L, 10000L, 200L), engine));
        orderManager.reEvaluateAonFacility(syntheticCommand, engine, events);

        assertThat(orderManager.aonRestingCount()).isEqualTo(0);
        assertThat(orderManager.getState(1L)).isNull();
        assertThat(orderManager.getState(2L)).isNull();

        // Events are only read HERE, after the full pass — exactly how
        // InstrumentProcessor routes aonResults in production.
        long aon1FillQty = events.stream()
                .filter(e -> e.orderId() == 1L
                        && (e.execType() == ExecType.FILL.wireValue()
                                || e.execType() == ExecType.PARTIAL_FILL.wireValue()))
                .mapToLong(MatchingEvent::fillQuantity)
                .sum();
        long aon2FillQty = events.stream()
                .filter(e -> e.orderId() == 2L
                        && (e.execType() == ExecType.FILL.wireValue()
                                || e.execType() == ExecType.PARTIAL_FILL.wireValue()))
                .mapToLong(MatchingEvent::fillQuantity)
                .sum();
        assertThat(aon1FillQty)
                .as("AON #1 aggressor fills read after the pass")
                .isEqualTo(100L);
        assertThat(aon2FillQty)
                .as("AON #2 aggressor fills read after the pass")
                .isEqualTo(80L);

        // No event may carry an orderId outside the participating set —
        // a stale/reset engine entry would surface as orderId 0.
        assertThat(events)
                .allSatisfy(e -> assertThat(e.orderId())
                        .as("event orderId (0 = overwritten/reset entry)")
                        .isIn(1L, 2L, 10L, 11L));
    }

    /// AC-AON-03 for a market order: an AON market order the book cannot fill in full is
    /// cancelled outright, with no New ack and no fill.
    @Test
    @DisplayName("aon market partial available cancels immediately")
    void aonMarketPartialAvailableCancelsImmediately() {
        orderManager.process(MatchingCommandFixtures.limitSell(10L, 10000L, 40L), engine);

        List<MatchingEvent> events = List.copyOf(orderManager.process(
                aonBuyWithType(1L, 0L, 100L, /*orderType=*/1 /*MARKET*/), engine));

        assertThat(events).extracting(MatchingEvent::execType).containsExactly(ExecType.CANCELLED.wireValue());
        assertThat(orderManager.getState(1L)).isNull();
        assertThat(orderManager.aonRestingCount()).isZero();
        assertThat(engine.asks().orderCount()).isEqualTo(1);
    }

    /// An AON fill-or-kill order the book can fill in full trades at once, never parked.
    @Test
    @DisplayName("aon fok with enough liquidity fills on submission")
    void aonFokWithEnoughLiquidityFillsOnSubmission() {
        orderManager.process(MatchingCommandFixtures.limitSell(10L, 10000L, 100L), engine);

        List<MatchingEvent> events = List.copyOf(orderManager.process(
                aonBuyWithType(1L, 10000L, 100L, /*orderType=*/3 /*FOK*/), engine));

        assertThat(events).filteredOn(e -> e.orderId() == 1L).extracting(MatchingEvent::execType)
                .containsExactly(ExecType.NEW.wireValue(), ExecType.FILL.wireValue());
        assertThat(orderManager.aonRestingCount()).isZero();
    }

    /// T-0044: a replace of a parked AON order takes it out of the facility; the replacement
    /// rests in the book as a plain order.
    @Test
    @DisplayName("a replace of a parked aon order moves it into the book")
    void aReplaceOfAParkedAonOrderMovesItIntoTheBook() {
        orderManager.process(aonBuy(1L, 10000L, 100L, 0), engine);
        assertThat(orderManager.aonRestingCount()).isEqualTo(1);

        List<MatchingEvent> events = List.copyOf(orderManager.process(
                MatchingCommandFixtures.cancelReplace(1L, 10000L, 100L), engine));

        assertThat(events).extracting(MatchingEvent::execType).containsExactly(ExecType.REPLACE.wireValue());
        assertThat(orderManager.aonRestingCount()).isZero();
        assertThat(engine.bids().orderCount()).isEqualTo(1);
        assertThat(orderManager.getState(1L).aonResting()).isFalse();
    }

    @Test
    @DisplayName("re-evaluating an empty facility adds no events")
    void reEvaluatingAnEmptyFacilityAddsNoEvents() {
        orderManager.process(MatchingCommandFixtures.limitSell(10L, 10000L, 100L), engine);
        List<MatchingEvent> events = new ArrayList<>();

        orderManager.reEvaluateAonFacility(syntheticCommand, engine, events);

        assertThat(events).isEmpty();
        assertThat(engine.asks().orderCount()).isEqualTo(1);
    }

    private static MutableMatchingCommand aonBuy(final long orderId, final long price, final long qty, final int tif) {
        return MatchingCommandFixtures.limitBuy(orderId, price, qty)
                .timeInForce(tif)
                .execInstFlags(ExecInstFlags.AON);
    }

    private static MutableMatchingCommand aonBuyWithType(final long orderId, final long price, final long qty,
                                                          final int orderType) {
        return MatchingCommandFixtures.limitBuy(orderId, price, qty)
                .orderType(orderType)
                .execInstFlags(ExecInstFlags.AON);
    }

    /// Local SyntheticMatchingCommand implementation used by the AON re-evaluation
    /// hook. Mirrors `MutableSyntheticMatchingCommand` in `market-app` (which lives
    /// outside the matching module's classpath).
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

        @Override public int commandType()          { return commandType; }
        @Override public int sessionId()            { return sessionId; }
        @Override public int instrumentId()         { return instrumentId; }
        @Override public long orderId()             { return orderId; }
        @Override public int side()                 { return side; }
        @Override public int orderType()            { return orderType; }
        @Override public int accountId()            { return accountId; }
        @Override public int firmId()               { return firmId; }
        @Override public long price()               { return price; }
        @Override public long stopPrice()           { return stopPrice; }
        @Override public long quantity()            { return quantity; }
        @Override public long displayQuantity()     { return displayQuantity; }
        @Override public long minQuantity()         { return minQuantity; }
        @Override public long receiptTimestampNs()  { return receiptTimestampNs; }
        @Override public String clOrdId()           { return clOrdId; }

        @Override public TestSyntheticMatchingCommand commandType(final int v) {
            this.commandType = v; return this; }
        @Override public TestSyntheticMatchingCommand sessionId(final int v) {
            this.sessionId = v; return this; }
        @Override public TestSyntheticMatchingCommand instrumentId(final int v) {
            this.instrumentId = v; return this; }
        @Override public TestSyntheticMatchingCommand orderId(final long v) {
            this.orderId = v; return this; }
        @Override public TestSyntheticMatchingCommand side(final int v) {
            this.side = v; return this; }
        @Override public TestSyntheticMatchingCommand orderType(final int v) {
            this.orderType = v; return this; }
        @Override public TestSyntheticMatchingCommand accountId(final int v) {
            this.accountId = v; return this; }
        @Override public TestSyntheticMatchingCommand firmId(final int v) {
            this.firmId = v; return this; }
        @Override public TestSyntheticMatchingCommand price(final long v) {
            this.price = v; return this; }
        @Override public TestSyntheticMatchingCommand stopPrice(final long v) {
            this.stopPrice = v; return this; }
        @Override public TestSyntheticMatchingCommand quantity(final long v) {
            this.quantity = v; return this; }
        @Override public TestSyntheticMatchingCommand displayQuantity(final long v) {
            this.displayQuantity = v; return this; }
        @Override public TestSyntheticMatchingCommand minQuantity(final long v) {
            this.minQuantity = v; return this; }
        @Override public TestSyntheticMatchingCommand receiptTimestampNs(final long v) {
            this.receiptTimestampNs = v; return this; }
        @Override public TestSyntheticMatchingCommand clOrdId(final String v) {
            this.clOrdId = v != null ? v : ""; return this; }

        @Override public void reset() {
            commandType = 0; sessionId = 0; instrumentId = 0; orderId = 0;
            side = 0; orderType = 0; accountId = 0; firmId = 0;
            price = 0; stopPrice = 0; quantity = 0; displayQuantity = 0;
            minQuantity = 0; receiptTimestampNs = 0; clOrdId = "";
        }
    }
}
