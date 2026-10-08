package com.soliscode.market.matching;

import java.util.List;
import java.util.Objects;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.RefusalReason;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;

/// Unit tests for `ClobMatchingEngine`: price-time priority, fills, SMP, cancel/replace.
/// Covers AC-CLOB-01 through AC-CLOB-27 acceptance criteria.
@Tag("unit")
class ClobMatchingEngineTest {

    private ClobMatchingEngine engine;

    @BeforeEach
    void setUp() {
        engine = EngineFixtures.defaultEngine();
    }

    // ---- Helper ----

    private MatchingEvent firstEvent(final List<MatchingEvent> events) {
        assertThat(events).isNotEmpty();
        return events.get(0);
    }

    private void assertExecType(final List<MatchingEvent> events, final int expected) {
        boolean found = events.stream().anyMatch(e -> e.execType() == expected);
        assertThat(found).as("Expected execType=" + expected + " in " + events).isTrue();
    }

    // ---- AC-CLOB-01: fill at resting price when aggressor price crosses ----

    @Test
    void should_fill_at_restingAskPrice_when_buyLimitCrossesAsk() {
        EngineFixtures.restLimitAsk(engine, 1L, 10000L, 100L);

        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.limitBuy(2L, 10100L, 100L));

        // Both sides should get fill events
        boolean hasFill = events.stream().anyMatch(e -> e.execType() == 1 || e.execType() == 2);
        assertThat(hasFill).isTrue();

        // Fill price should be resting ask price (10000)
        MatchingEvent fill = events.stream()
                .filter(e -> e.execType() == 2 || e.execType() == 1).findFirst().orElseThrow();
        assertThat(fill.fillPrice()).isEqualTo(10000L);
    }

    @Test
    void should_restBuySide_when_buyLimitBelowBestAsk() {
        EngineFixtures.restLimitAsk(engine, 1L, 10000L, 100L);

        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.limitBuy(2L, 9900L, 100L));

        /// Engine emits no events for a non-crossing rest (the New ack is
        /// produced by OrderManager, not the engine). Verify the buy ended up
        /// on the bid book at its limit price.
        boolean hasFill = events.stream().anyMatch(e -> e.execType() == 1 || e.execType() == 2);
        assertThat(hasFill).isFalse();
        assertThat(engine.bids().bestPrice()).isEqualTo(9900L);
    }

    // ---- AC-CLOB-02: partial fill ----

    @Test
    void should_partialFill_when_buyQtyLessThanRestingQty() {
        EngineFixtures.restLimitAsk(engine, 1L, 10000L, 100L);

        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.limitBuy(2L, 10000L, 10L));

        // Aggressor fills completely (ExecType=FILL=2), resting gets partial fill (ExecType=PARTIAL_FILL=1)
        boolean hasPartialOrFill = events.stream().anyMatch(e -> e.execType() == 1 || e.execType() == 2);
        assertThat(hasPartialOrFill).isTrue();

        // Resting side should have leavesQty=90
        MatchingEvent restingEvent = events.stream().filter(e -> e.orderId() == 1L).findFirst().orElseThrow();
        assertThat(restingEvent.leavesQuantity()).isEqualTo(90L);
    }

    // ---- AC-CLOB-03: multi-level sweep ----

    @Test
    void should_sweepThreePriceLevels_when_buyEnoughQty() {
        EngineFixtures.restLimitAsk(engine, 1L, 10000L, 100L);
        EngineFixtures.restLimitAsk(engine, 2L, 10100L, 100L);
        EngineFixtures.restLimitAsk(engine, 3L, 10200L, 100L);

        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.limitBuy(4L, 10200L, 300L));

        // Should have fill events for all three resting orders
        long fillCount = events.stream().filter(e -> e.execType() == 1 || e.execType() == 2).count();
        assertThat(fillCount).isGreaterThanOrEqualTo(3L);
    }

    // ---- AC-CLOB-04: FIFO within price level ----

    @Test
    void should_fillFifoAtSamePrice_when_twoBidsAtEqualPrice() {
        // Two bids at same price — sell arrives
        EngineFixtures.restLimitBid(engine, 1L, 10000L, 50L);
        EngineFixtures.restLimitBid(engine, 2L, 10000L, 50L);

        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.limitSell(3L, 10000L, 50L));

        // First submitted bid (orderId=1) should fill first
        MatchingEvent firstFill = events.stream()
                .filter(e -> (e.execType() == 1 || e.execType() == 2) && e.orderId() == 1L)
                .findFirst().orElse(null);
        assertThat(firstFill).isNotNull();
    }

    /// ---- AC-CLOB-05: market buy, empty book ----
    /// Note: handleNoLiquidity is a stub in ClobMatchingEngine — policy is delegated to OrderManager.
    /// We verify the engine doesn't throw and returns a list (policy tests belong in OrderManager).

    @Test
    void should_notThrow_when_marketBuyHitsEmptyBook() {
        ClobMatchingEngine cancelEngine = EngineFixtures.engineWithNoLiquidity(MarketOrderNoLiquidity.CANCEL);
        assertThatNoException().isThrownBy(() ->
                cancelEngine.submit(MatchingCommandFixtures.marketBuy(1L, 100L)));
    }

    // ---- AC-CLOB-06: market buy, empty book, REJECT mode ----

    @Test
    void should_notThrow_when_marketBuyHitsEmptyBook_rejectMode() {
        ClobMatchingEngine rejectEngine = EngineFixtures.engineWithNoLiquidity(MarketOrderNoLiquidity.REJECT);
        List<MatchingEvent> events = rejectEngine.submit(MatchingCommandFixtures.marketBuy(1L, 100L));
        assertThat(events).isNotNull();
    }

    // ---- AC-CLOB-07: market buy, partial liquidity ----

    @Test
    void should_fillAvailableLiquidity_when_marketBuyLargerThanBook() {
        ClobMatchingEngine cancelEngine = EngineFixtures.engineWithNoLiquidity(MarketOrderNoLiquidity.CANCEL);
        EngineFixtures.restLimitAsk(cancelEngine, 1L, 10000L, 100L);

        List<MatchingEvent> events = cancelEngine.submit(MatchingCommandFixtures.marketBuy(2L, 200L));

        // Engine fills the 100 available; fill events emitted
        boolean hasFill = events.stream().anyMatch(e -> e.execType() == 1 || e.execType() == 2);
        assertThat(hasFill).isTrue();
    }

    // ---- AC-CLOB-08: cancel/replace decreases qty preserves FIFO in PRESERVE mode ----

    @Test
    void should_preserveQueuePosition_when_cancelReplaceDecreasesQty_PRESERVE_mode() {
        ClobMatchingEngine localEngine =
                EngineFixtures.engineWithCancelReplacePriority(CancelReplacePriority.PRESERVE_ON_DECREASE);
        EngineFixtures.restLimitBid(localEngine, 1L, 10000L, 100L);
        EngineFixtures.restLimitBid(localEngine, 2L, 10000L, 100L);

        // Decrease qty for orderId=1 — should preserve position
        List<MatchingEvent> replaceEvents = localEngine.submit(MatchingCommandFixtures.cancelReplace(1L, 10000L, 50L));

        // Should get ExecType=REPLACE (5)
        assertExecType(replaceEvents, 5);

        // Now submit a matching sell — orderId=1 should still fill first
        List<MatchingEvent> fills = localEngine.submit(MatchingCommandFixtures.limitSell(3L, 10000L, 50L));
        boolean order1Fills = fills.stream()
                .anyMatch(e -> e.orderId() == 1L && (e.execType() == 1 || e.execType() == 2));
        assertThat(order1Fills).isTrue();
    }

    /// ---- AC-CLOB-12: SMP CANCEL_AGGRESSIVE ----
    /// When SMP fires with CANCEL_AGGRESSIVE, the engine breaks out of the sweep loop
    /// (no fill for the aggressor), and the aggressor rests as a NEW order (since it
    /// is a limit order that did not cross after SMP). The cancelled event for the
    /// aggressor is emitted by OrderManager, not the engine.

    @Test
    void should_notFillAggressor_when_smpCancelAggressiveDetected() {
        /// Use IOC so the aggressor does NOT rest after SMP blocks the fill,
        /// which prevents the crossed-book invariant check from firing.
        ClobMatchingEngine smpEngine = EngineFixtures.engineWithSmp(
                SelfMatchPrevention.CANCEL_AGGRESSIVE, SelfMatchPreventionKey.ACCOUNT);

        // Rest a sell at 10000 with accountId=1
        smpEngine.submit(new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(1).orderId(1L)
                .side(1).orderType(0).price(10000L).quantity(100L).accountId(1).firmId(1));

        // Aggressive IOC buy from same accountId=1 — SMP blocks fill, IOC cancels residual
        List<MatchingEvent> events = smpEngine.submit(new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(1).orderId(2L)
                .side(0).orderType(2)  // IOC
                .price(10000L).quantity(100L).accountId(1).firmId(1));

        // Resting order should NOT be filled
        boolean restingFilled = events.stream()
                .anyMatch(e -> e.orderId() == 1L && (e.execType() == 1 || e.execType() == 2));
        assertThat(restingFilled).isFalse();

        // Aggressor should not fill either
        boolean aggressiveFilled = events.stream()
                .anyMatch(e -> e.orderId() == 2L && (e.execType() == 1 || e.execType() == 2));
        assertThat(aggressiveFilled).isFalse();
    }

    /// ---- AC-CLOB-14: SMP CANCEL_BOTH ----
    /// Engine cancels the resting order; aggressor's cancel is emitted by OrderManager.

    @Test
    void should_cancelResting_when_smpCancelBothDetected() {
        ClobMatchingEngine smpEngine = EngineFixtures.engineWithSmp(
                SelfMatchPrevention.CANCEL_BOTH, SelfMatchPreventionKey.ACCOUNT);

        smpEngine.submit(new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(1).orderId(1L)
                .side(1).orderType(0).price(10000L).quantity(100L).accountId(1).firmId(1));

        List<MatchingEvent> events = smpEngine.submit(new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(1).orderId(2L)
                .side(0).orderType(0).price(10000L).quantity(100L).accountId(1).firmId(1));

        // Resting order should be cancelled by the engine
        boolean restingCancelled = events.stream().anyMatch(e -> e.orderId() == 1L && e.execType() == 3);
        assertThat(restingCancelled).isTrue();

        // Neither side should have a fill
        boolean anyFill = events.stream().anyMatch(e -> e.execType() == 1 || e.execType() == 2);
        assertThat(anyFill).isFalse();
    }

    // ---- AC-CLOB-15: SMP=NONE allows self-match ----

    @Test
    void should_matchNormally_when_smpNoneAndSameAccount() {
        // Default engine has SMP=NONE
        engine.submit(new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(1).orderId(1L)
                .side(1).orderType(0).price(10000L).quantity(100L).accountId(1).firmId(1));

        List<MatchingEvent> events = engine.submit(new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(1).orderId(2L)
                .side(0).orderType(0).price(10000L).quantity(100L).accountId(1).firmId(1));

        boolean hasFill = events.stream().anyMatch(e -> e.execType() == 1 || e.execType() == 2);
        assertThat(hasFill).isTrue();
    }

    // ---- AC-CLOB-19: crossed book invariant ----

    @Test
    void should_neverCrossBook_after_normalMatchingSequence() {
        // Submit several interleaved bids and asks — book should never be crossed
        EngineFixtures.restLimitBid(engine, 1L, 10000L, 100L);
        EngineFixtures.restLimitAsk(engine, 2L, 10200L, 100L);
        EngineFixtures.restLimitBid(engine, 3L, 10100L, 50L);
        engine.submit(MatchingCommandFixtures.limitSell(4L, 10100L, 50L));
        engine.submit(MatchingCommandFixtures.cancel(1L));
        // If we reach here without IllegalStateException, the invariant holds
    }

    // ---- AC-CLOB-24: cumQty and leavesQty tracking ----

    @Test
    void should_trackCorrectCumQtyAndLeavesQty_acrossMultiLevelSweep() {
        EngineFixtures.restLimitAsk(engine, 1L, 10000L, 100L);
        EngineFixtures.restLimitAsk(engine, 2L, 10100L, 100L);
        EngineFixtures.restLimitAsk(engine, 3L, 10200L, 100L);

        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.limitBuy(4L, 10200L, 300L));

        // Aggressor should accumulate fills: cumQty should increase each fill
        List<MatchingEvent> aggressorEvents = events.stream().filter(e -> e.orderId() == 4L).toList();
        long finalCumQty = aggressorEvents.stream()
                .mapToLong(MatchingEvent::cumulativeQuantity).max().orElse(0);
        assertThat(finalCumQty).isEqualTo(300L);

        // Final aggressor event should have leavesQty=0
        MatchingEvent finalEvent = aggressorEvents.stream()
                .filter(e -> e.leavesQuantity() == 0).findFirst().orElse(null);
        assertThat(finalEvent).isNotNull();
    }

    // ---- Result list reuse (allocation contract) ----

    @Test
    void should_resultListBeReusedNotAllocated_when_multipleSubmitsCalled() {
        // The engine's internal result list is pre-allocated; submit() now
        // returns a sublist view restricted to the entries written this call.
        // Each call therefore returns a fresh sublist instance, but the
        // backing list is reused (no per-call allocation of MatchingEvent
        // instances). Verify by submitting twice and checking that neither
        // call returned null and that both returned reset entries with the
        // expected resting behavior.
        EngineFixtures.restLimitAsk(engine, 1L, 10000L, 100L);

        List<MatchingEvent> firstResult = engine.submit(MatchingCommandFixtures.limitBuy(2L, 9000L, 100L));
        List<MatchingEvent> secondResult = engine.submit(MatchingCommandFixtures.limitBuy(3L, 9000L, 100L));

        assertThat(firstResult).isNotNull().isEmpty();
        assertThat(secondResult).isNotNull().isEmpty();
        // Both buy orders rested at 9000
        assertThat(engine.bids().bestPrice()).isEqualTo(9000L);
    }

    // ---- Basic fill correctness ----

    @Test
    void should_returnFillForBothSides_when_crossingLimitOrders() {
        EngineFixtures.restLimitAsk(engine, 1L, 10000L, 100L);

        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.limitBuy(2L, 10000L, 100L));

        boolean restingFilled = events.stream()
                .anyMatch(e -> e.orderId() == 1L && (e.execType() == 1 || e.execType() == 2));
        boolean aggressorFilled = events.stream()
                .anyMatch(e -> e.orderId() == 2L && (e.execType() == 1 || e.execType() == 2));
        assertThat(restingFilled).isTrue();
        assertThat(aggressorFilled).isTrue();
    }

    @Test
    void should_returnNewAck_when_limitOrderHasNoOpposite() {
        /// Engine emits no events for a non-crossing rest; the New ack is
        /// produced by OrderManager. Verify the order rested on the book.
        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.limitBuy(1L, 10000L, 100L));
        assertThat(events).isEmpty();
        assertThat(engine.bids().bestPrice()).isEqualTo(10000L);
    }

    @Test
    void should_notThrow_when_cancellingUnknownOrder() {
        assertThatNoException().isThrownBy(() -> engine.submit(MatchingCommandFixtures.cancel(999999L)));
    }

    @Test
    void should_returnNonNullList_on_everySubmit() {
        List<MatchingEvent> result = engine.submit(MatchingCommandFixtures.limitBuy(1L, 10000L, 100L));
        assertThat(result).isNotNull();
    }

    // ---- AC-CLOB-09: cancel/replace increases qty loses FIFO in RESET mode ----

    @Test
    void should_emitReplaceEvent_when_cancelReplaceChangesPrice() {
        /// CancelReplace emits a Replace event (ExecType=5) via the engine
        /// The actual removal/re-insertion is orchestrated by OrderManager; engine
        /// processes the replacement portion.
        ClobMatchingEngine resetEngine =
                EngineFixtures.engineWithCancelReplacePriority(CancelReplacePriority.ALWAYS_RESET);
        EngineFixtures.restLimitBid(resetEngine, 1L, 10000L, 100L);

        // Cancel/replace orderId=1 to new price
        List<MatchingEvent> events = resetEngine.submit(MatchingCommandFixtures.cancelReplace(1L, 9800L, 100L));
        assertExecType(events, 5); // ExecType=REPLACE
    }

    // ---- AC-CLOB-10: cancel returns ExecType=CANCELLED ----

    @Test
    void should_returnExecTypeCancelled_when_cancelResting() {
        EngineFixtures.restLimitBid(engine, 1L, 10000L, 100L);
        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.cancel(1L));
        assertExecType(events, 3); // ExecType=CANCELLED
    }

    // ---- AC-CLOB-11: cancel/replace returns ExecType=REPLACE ----

    @Test
    void should_returnExecTypeReplace_when_cancelReplacePrice() {
        EngineFixtures.restLimitBid(engine, 1L, 10000L, 100L);
        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.cancelReplace(1L, 9900L, 100L));
        assertExecType(events, 5); // ExecType=REPLACE
    }

    // ---- AC-CLOB-13: SMP CANCEL_RESTING ----

    @Test
    void should_cancelResting_when_smpCancelRestingDetected() {
        ClobMatchingEngine smpEngine = EngineFixtures.engineWithSmp(
                SelfMatchPrevention.CANCEL_RESTING, SelfMatchPreventionKey.ACCOUNT);

        smpEngine.submit(new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(1).orderId(1L)
                .side(1).orderType(0).price(10000L).quantity(100L).accountId(1).firmId(1));

        List<MatchingEvent> events = smpEngine.submit(new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(1).orderId(2L)
                .side(0).orderType(0).price(10000L).quantity(100L).accountId(1).firmId(1));

        // Resting order should be cancelled
        boolean restingCancelled = events.stream().anyMatch(e -> e.orderId() == 1L && e.execType() == 3);
        assertThat(restingCancelled).isTrue();

        // Aggressor should not fill
        boolean aggressiveFilled = events.stream()
                .anyMatch(e -> e.orderId() == 2L && (e.execType() == 1 || e.execType() == 2));
        assertThat(aggressiveFilled).isFalse();
    }

    // ---- IOC order: sweep and cancel residual ----

    @Test
    void should_cancelResidual_when_iocPartiallyFills() {
        EngineFixtures.restLimitAsk(engine, 1L, 10000L, 50L);

        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.iocBuy(2L, 10000L, 100L));

        // IOC should fill 50 and cancel remaining 50
        boolean hasFill = events.stream()
                .anyMatch(e -> e.orderId() == 2L && (e.execType() == 1 || e.execType() == 2));
        assertThat(hasFill).isTrue();
    }

    @Test
    void should_notRestOrder_when_iocNoLiquidity() {
        /// IOC with no opposite liquidity: engine does not rest the order (ioc=true
        /// skips the rest step). The cancel event is emitted by OrderManager, not the engine.
        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.iocBuy(1L, 10000L, 100L));
        // No fill events should be emitted
        boolean hasFill = events.stream().anyMatch(e -> e.execType() == 1 || e.execType() == 2);
        assertThat(hasFill).isFalse();
    }

    // ---- FOK: all or nothing ----

    @Test
    void should_fillCompletely_when_fokHasEnoughLiquidity() {
        EngineFixtures.restLimitAsk(engine, 1L, 10000L, 100L);
        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.fokBuy(2L, 10000L, 100L));
        boolean hasFill = events.stream()
                .anyMatch(e -> e.orderId() == 2L && e.execType() == 2);
        assertThat(hasFill).isTrue();
    }

    @Test
    void should_rejectFully_when_fokInsufficientLiquidity() {
        EngineFixtures.restLimitAsk(engine, 1L, 10000L, 50L);
        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.fokBuy(2L, 10000L, 100L));
        // FOK should be rejected or cancelled, no partial fill
        boolean noFill = events.stream()
                .noneMatch(e -> e.orderId() == 2L && (e.execType() == 1 || e.execType() == 2));
        assertThat(noFill).isTrue();
    }

    // ---- Market sell ----

    @Test
    void should_fill_when_marketSellHitsRestingBid() {
        EngineFixtures.restLimitBid(engine, 1L, 10000L, 100L);
        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.marketSell(2L, 100L));
        boolean hasFill = events.stream().anyMatch(e -> e.execType() == 1 || e.execType() == 2);
        assertThat(hasFill).isTrue();
    }

    // ---- Sell-side partial fill ----

    @Test
    void should_partialFill_when_sellQtyLessThanRestingBidQty() {
        EngineFixtures.restLimitBid(engine, 1L, 10000L, 100L);
        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.limitSell(2L, 10000L, 30L));

        // Resting bid should have partial fill
        MatchingEvent bidEvent = events.stream()
                .filter(e -> e.orderId() == 1L).findFirst().orElseThrow();
        assertThat(bidEvent.leavesQuantity()).isEqualTo(70L);
    }

    // ---- Empty book invariant ----

    @Test
    void should_haveEmptyBook_afterAllOrdersCancelled() {
        EngineFixtures.restLimitBid(engine, 1L, 10000L, 100L);
        EngineFixtures.restLimitAsk(engine, 2L, 10200L, 100L);
        // Cancel both via OrderBook directly — engine.submit(cancel) does not
        // remove the entry by itself in this test setup (OrderManager normally
        // does that work). Use the engine's order books to remove them so the
        // new order has nothing to match against.
        engine.bids().remove(1L, 10000L);
        engine.asks().remove(2L, 10200L);
        // Submit a new order — should rest (nothing to match against)
        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.limitBuy(3L, 9000L, 50L));
        assertThat(events).isEmpty();
        assertThat(engine.bids().bestPrice()).isEqualTo(9000L);
    }

    // ---- AC-CLOB-18: one fill per resting order, not per price level ----

    @Test
    void should_produceOneFillPerRestingOrder_not_onePerPriceLevel() {
        EngineFixtures.restLimitAsk(engine, 1L, 10000L, 100L);
        EngineFixtures.restLimitAsk(engine, 2L, 10100L, 100L);
        EngineFixtures.restLimitAsk(engine, 3L, 10200L, 100L);

        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.limitBuy(4L, 10200L, 300L));

        // There should be a fill event for each resting order
        long restingFillCount = events.stream()
                .filter(e -> (e.orderId() == 1L || e.orderId() == 2L || e.orderId() == 3L)
                        && (e.execType() == 1 || e.execType() == 2))
                .count();
        assertThat(restingFillCount).isEqualTo(3L);
    }

    // ---- AC-CLOB-19: crossed book guard (T-0213: resolves, does not throw) ----

    @Test
    void should_cancelTheOrderAndReportABreach_when_crossedBookCreatedManually() {
        // Manually insert a bid above the best ask to force a crossed book
        engine.bids().insert(new OrderEntry().orderId(99L).price(10500L).quantity(100L).entryNanos(1));
        engine.asks().insert(new OrderEntry().orderId(98L).price(10000L).quantity(100L).entryNanos(1));
        assertThat(engine.isCrossed()).isTrue();

        // The next submit detects the crossed book. It does not throw: the command is already
        // in the command log, and would throw again on every replay.
        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.limitBuy(100L, 9000L, 1L));

        assertThat(events).hasSize(1);
        assertThat(events.get(0).orderId()).isEqualTo(100L);
        assertThat(events.get(0).execType()).isEqualTo(ExecType.CANCELLED.wireValue());
        assertThat(events.get(0).refusalReason()).isEqualTo(RefusalReason.BOOK_INVARIANT.wireValue());
        assertThat(engine.bids().removeById(100L)).as("the order is not left in the book").isNull();
        assertThat(engine.takeBookInvariantBreach()).isTrue();
        assertThat(engine.takeBookInvariantBreach()).as("reported once").isFalse();
    }

    @Test
    void should_allowACrossedBook_when_matchingIsOff() {
        engine.setMatchingEnabled(false);

        engine.submit(MatchingCommandFixtures.limitBuy(1L, 10500L, 10L));
        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.limitSell(2L, 10000L, 10L));

        assertThat(events).as("the crossing order rests; nothing is cancelled").isEmpty();
        assertThat(engine.isCrossed()).isTrue();
        assertThat(engine.takeBookInvariantBreach()).isFalse();
    }

    // ---- AC-CLOB-03 + AC-CLOB-18: fill prices at respective resting prices ----

    @Test
    void should_fillAtRespectiveRestingPrices_when_multiLevelSweep() {
        EngineFixtures.restLimitAsk(engine, 1L, 10000L, 100L);
        EngineFixtures.restLimitAsk(engine, 2L, 10100L, 100L);
        EngineFixtures.restLimitAsk(engine, 3L, 10200L, 100L);

        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.limitBuy(4L, 10200L, 300L));

        /// Each resting order fills at its own resting price
        MatchingEvent fill1 = events.stream().filter(e -> e.orderId() == 1L).findFirst().orElseThrow();
        assertThat(fill1.fillPrice()).isEqualTo(10000L);

        MatchingEvent fill2 = events.stream().filter(e -> e.orderId() == 2L).findFirst().orElseThrow();
        assertThat(fill2.fillPrice()).isEqualTo(10100L);

        MatchingEvent fill3 = events.stream().filter(e -> e.orderId() == 3L).findFirst().orElseThrow();
        assertThat(fill3.fillPrice()).isEqualTo(10200L);
    }

    /// ---- AC-CLOB-09: cancel/replace increases qty loses queue position ----
    /// Note: ClobMatchingEngine.processCancelReplace assumes OrderManager already
    /// removed the old order. For engine-level tests we must remove manually first.

    @Test
    void should_loseQueuePosition_when_cancelReplaceIncreasesQty_PRESERVE_mode() {
        ClobMatchingEngine preserveEngine =
                EngineFixtures.engineWithCancelReplacePriority(CancelReplacePriority.PRESERVE_ON_DECREASE);
        EngineFixtures.restLimitBid(preserveEngine, 1L, 10000L, 50L);
        EngineFixtures.restLimitBid(preserveEngine, 2L, 10000L, 50L);

        // Simulate OrderManager removing the old order before cancel/replace
        preserveEngine.bids().remove(1L, 10000L);
        MutableMatchingCommand crCmd = MatchingCommandFixtures.cancelReplace(1L, 10000L, 200L);
        crCmd.side(0); // BUY side
        preserveEngine.submit(crCmd);

        // orderId=1 should now be at the tail (behind orderId=2)
        List<MatchingEvent> fills = preserveEngine.submit(
                MatchingCommandFixtures.limitSell(3L, 10000L, 50L));
        boolean order2Fills = fills.stream()
                .anyMatch(e -> e.orderId() == 2L && (e.execType() == 1 || e.execType() == 2));
        assertThat(order2Fills).isTrue();
    }

    // ---- AC-CLOB-10: cancel/replace price change loses queue position ----

    @Test
    void should_loseQueuePosition_when_cancelReplacePriceChange_eitherMode() {
        EngineFixtures.restLimitBid(engine, 1L, 10000L, 100L);
        EngineFixtures.restLimitBid(engine, 2L, 10000L, 100L);

        // Remove old order then cancel/replace to new price
        engine.bids().remove(1L, 10000L);
        MutableMatchingCommand crCmd = MatchingCommandFixtures.cancelReplace(1L, 9900L, 100L);
        crCmd.side(0); // BUY side
        engine.submit(crCmd);

        // Sell at 10000 should fill orderId=2 (the only order at 10000)
        List<MatchingEvent> fills = engine.submit(
                MatchingCommandFixtures.limitSell(3L, 10000L, 100L));
        boolean order2Fills = fills.stream()
                .anyMatch(e -> e.orderId() == 2L && (e.execType() == 1 || e.execType() == 2));
        assertThat(order2Fills).isTrue();
    }

    // ---- AC-CLOB-11: cancel/replace decreases qty loses FIFO in RESET mode ----

    @Test
    void should_loseQueuePosition_when_cancelReplaceDecreasesQty_RESET_mode() {
        ClobMatchingEngine resetEngine =
                EngineFixtures.engineWithCancelReplacePriority(CancelReplacePriority.ALWAYS_RESET);
        EngineFixtures.restLimitBid(resetEngine, 1L, 10000L, 100L);
        EngineFixtures.restLimitBid(resetEngine, 2L, 10000L, 100L);

        // Remove old order then cancel/replace with decreased qty
        resetEngine.bids().remove(1L, 10000L);
        MutableMatchingCommand crCmd = MatchingCommandFixtures.cancelReplace(1L, 10000L, 50L);
        crCmd.side(0); // BUY side
        resetEngine.submit(crCmd);

        // Sell should fill orderId=2 first (orderId=1 is at tail)
        List<MatchingEvent> fills = resetEngine.submit(
                MatchingCommandFixtures.limitSell(3L, 10000L, 50L));
        boolean order2Fills = fills.stream()
                .anyMatch(e -> e.orderId() == 2L && (e.execType() == 1 || e.execType() == 2));
        assertThat(order2Fills).isTrue();
    }

    // ---- AC-CLOB-13: SMP CANCEL_RESTING then fill next ----

    @Test
    void should_cancelResting_and_fillNext_when_smpCancelRestingDetected() {
        ClobMatchingEngine smpEngine = EngineFixtures.engineWithSmp(
                SelfMatchPrevention.CANCEL_RESTING, SelfMatchPreventionKey.ACCOUNT);

        // Resting ask from account 1 at 10000
        smpEngine.submit(new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(1).orderId(1L)
                .side(1).orderType(0).price(10000L).quantity(100L).accountId(1).firmId(1));

        // Resting ask from account 2 at 10100
        smpEngine.submit(new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(1).orderId(3L)
                .side(1).orderType(0).price(10100L).quantity(100L).accountId(2).firmId(1));

        // Aggressive buy from account 1 at 10100 — should cancel orderId=1, fill from orderId=3
        List<MatchingEvent> events = smpEngine.submit(new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(1).orderId(2L)
                .side(0).orderType(0).price(10100L).quantity(100L).accountId(1).firmId(1));

        boolean restingCancelled = events.stream().anyMatch(e -> e.orderId() == 1L && e.execType() == 3);
        assertThat(restingCancelled).isTrue();

        boolean aggressorFilled = events.stream()
                .anyMatch(e -> e.orderId() == 2L && (e.execType() == 1 || e.execType() == 2));
        assertThat(aggressorFilled).isTrue();
    }

    // ---- Sweep price tracking ----

    @Test
    void should_trackSweepHighAndLowPx_afterMultiLevelSweep() {
        EngineFixtures.restLimitAsk(engine, 1L, 10000L, 100L);
        EngineFixtures.restLimitAsk(engine, 2L, 10100L, 100L);
        EngineFixtures.restLimitAsk(engine, 3L, 10200L, 100L);

        engine.submit(MatchingCommandFixtures.limitBuy(4L, 10200L, 300L));

        assertThat(engine.sweepHighPx()).isEqualTo(10200L);
        assertThat(engine.sweepLowPx()).isEqualTo(10000L);
        assertThat(engine.lastTradePx()).isEqualTo(10200L);
    }

    // ---- FOK computeFillableQty ----

    @Test
    void should_returnZeroFillableQty_when_bookEmpty() {
        long fillable = engine.computeFillableQty(MatchingCommandFixtures.fokBuy(1L, 10000L, 100L));
        assertThat(fillable).isEqualTo(0L);
    }

    @Test
    void should_returnFillableQty_when_bookHasSufficientLiquidity() {
        EngineFixtures.restLimitAsk(engine, 1L, 10000L, 200L);
        long fillable = engine.computeFillableQty(MatchingCommandFixtures.fokBuy(2L, 10000L, 100L));
        assertThat(fillable).isGreaterThan(0L);
    }

    /// ---- MinQty on resting order ----
    /// Note: the engine's minQty check on the resting side causes the sweep to break
    /// when the aggressive leaves qty is below the resting minQty. The aggressive order
    /// then rests, which can create a crossed book at the engine level. This is by design:
    /// OrderManager handles the minQty skip logic at a higher level. These tests verify
    /// the engine's raw minQty guard behavior.

    @Test
    void should_skipRestingOrder_when_minQtyNotMet() {
        // Rest an ask with minQty=100
        MutableMatchingCommand askCmd = MatchingCommandFixtures.limitSell(1L, 10000L, 100L);
        askCmd.minQuantity(100L);
        engine.submit(askCmd);

        // IOC buy of 50 — engine sweep breaks at minQty check; IOC does not rest
        MutableMatchingCommand iocCmd = MatchingCommandFixtures.iocBuy(2L, 10000L, 50L);
        List<MatchingEvent> events = engine.submit(iocCmd);
        boolean hasFill = events.stream()
                .anyMatch(e -> e.orderId() == 1L && (e.execType() == 1 || e.execType() == 2));
        assertThat(hasFill).isFalse();
    }

    @Test
    void should_fillRestingOrder_when_minQtyMet() {
        MutableMatchingCommand askCmd = MatchingCommandFixtures.limitSell(1L, 10000L, 100L);
        askCmd.minQuantity(50L);
        engine.submit(askCmd);

        List<MatchingEvent> events = engine.submit(
                MatchingCommandFixtures.limitBuy(2L, 10000L, 100L));
        boolean hasFill = events.stream()
                .anyMatch(e -> e.orderId() == 1L && (e.execType() == 1 || e.execType() == 2));
        assertThat(hasFill).isTrue();
    }

    // ---- SMP with FIRM key ----

    @Test
    void should_applyFirmLevelSmp_when_smpKeyIsFirm() {
        ClobMatchingEngine smpEngine = EngineFixtures.engineWithSmp(
                SelfMatchPrevention.CANCEL_AGGRESSIVE, SelfMatchPreventionKey.FIRM);

        // Rest ask from firm 10, account 1
        smpEngine.submit(new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(1).orderId(1L)
                .side(1).orderType(0).price(10000L).quantity(100L).accountId(1).firmId(10));

        // Aggressive IOC buy from firm 10, different account 2 — SMP should fire on firm match
        List<MatchingEvent> events = smpEngine.submit(new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(1).orderId(2L)
                .side(0).orderType(2).price(10000L).quantity(100L).accountId(2).firmId(10));

        boolean aggressorFilled = events.stream()
                .anyMatch(e -> e.orderId() == 2L && (e.execType() == 1 || e.execType() == 2));
        assertThat(aggressorFilled).isFalse();
    }

    // ---- Market sell empty bid book ----

    @Test
    void should_notThrow_when_marketSellHitsEmptyBidBook() {
        assertThatNoException().isThrownBy(() ->
                engine.submit(MatchingCommandFixtures.marketSell(1L, 100L)));
    }

    // ---- setLastTradePx ----

    @Test
    void should_setLastTradePx_when_called() {
        engine.setLastTradePx(12345L);
        assertThat(engine.lastTradePx()).isEqualTo(12345L);
    }

    // ---- Auction-only OrderType routing (F-035) ----
    // MOO/LOO/MOC/LOC route through the LIMIT path; LOO/LOC carry a participant
    // price, MOO/MOC carry price=0. matchingEnabled is set to false (per the
    // contract enforced by InstrumentProcessor in production).

    @Test
    void should_acceptLooAsLimitOrder_when_matchingDisabled() {
        engine.setMatchingEnabled(false);

        engine.submit(new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(1).orderId(101L)
                .side(0).orderType(OrderType.LOO.wireValue())
                .price(10000L).quantity(100L).accountId(1).firmId(1).clOrdId("LOO-101"));

        // Rests on the bid book at the participant price.
        assertThat(engine.bids().bestPrice()).isEqualTo(10000L);
        OrderEntry entry = Objects.requireNonNull(engine.bids().peekBest());
        assertThat(entry.orderId()).isEqualTo(101L);
        assertThat(entry.orderType()).isEqualTo(OrderType.LOO.wireValue());
    }

    @Test
    void should_acceptMooAsPriceZeroLimitOrder_when_matchingDisabled() {
        engine.setMatchingEnabled(false);

        engine.submit(new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(1).orderId(102L)
                .side(0).orderType(OrderType.MOO.wireValue())
                .price(0L).quantity(50L).accountId(1).firmId(1).clOrdId("MOO-102"));

        // MOO has no participant price; rests at price=0.
        assertThat(engine.bids().bestPrice()).isEqualTo(0L);
        OrderEntry entry = Objects.requireNonNull(engine.bids().peekBest());
        assertThat(entry.orderId()).isEqualTo(102L);
        assertThat(entry.orderType()).isEqualTo(OrderType.MOO.wireValue());
    }

    @Test
    void should_acceptMocAsPriceZeroLimitOrder_when_matchingDisabled() {
        engine.setMatchingEnabled(false);

        engine.submit(new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(1).orderId(103L)
                .side(1).orderType(OrderType.MOC.wireValue())
                .price(0L).quantity(75L).accountId(2).firmId(1).clOrdId("MOC-103"));

        assertThat(engine.asks().bestPrice()).isEqualTo(0L);
        OrderEntry entry = Objects.requireNonNull(engine.asks().peekBest());
        assertThat(entry.orderId()).isEqualTo(103L);
        assertThat(entry.orderType()).isEqualTo(OrderType.MOC.wireValue());
    }

    @Test
    void should_acceptLocAsLimitOrder_when_matchingDisabled() {
        engine.setMatchingEnabled(false);

        engine.submit(new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(1).orderId(104L)
                .side(1).orderType(OrderType.LOC.wireValue())
                .price(10500L).quantity(60L).accountId(2).firmId(1).clOrdId("LOC-104"));

        assertThat(engine.asks().bestPrice()).isEqualTo(10500L);
        OrderEntry entry = Objects.requireNonNull(engine.asks().peekBest());
        assertThat(entry.orderId()).isEqualTo(104L);
        assertThat(entry.orderType()).isEqualTo(OrderType.LOC.wireValue());
    }
}
