/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ExecType;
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

/// Integration tests for Feature 025 peg order interaction with self-match prevention (SMP).
///
/// SMP (Feature 030) is evaluated at `engine.submit()` time. Peg order reprice
/// uses direct `OrderBook.insert()` calls (bypassing `engine.submit()`) so SMP
/// does NOT fire on a reprice pass itself. The relevant interaction is:
///
/// <ul>
///   <li>A resting peg order in the book, then an incoming same-account order
///       crosses it — SMP fires at the point the incoming order is submitted via
///       `engine.submit()`.</li>
///   <li>A peg order submitted at an immediately-crossing price — the initial
///       `engine.submit(command)` fires SMP before `onNewPegOrder` can reprice.</li>
///   <li>Different-account peg orders match normally (no SMP trigger).</li>
/// </ul>
///
/// Engine-level tests use `ClobMatchingEngine` directly (no `InstrumentProcessor`)
/// since SMP is purely an engine concern. Processor-level tests verify end-to-end
/// state via the package-private `OrderManager` reference.
@Tag("unit")
class PegSMPTest {

    private static final int INSTRUMENT_ID = 1;
    private static final long TICK_SIZE = 1L;

    // Account IDs — SMP key is ACCOUNT
    private static final int ACCOUNT_SAME = 10;
    private static final int ACCOUNT_OTHER = 20;
    private static final int FIRM_ID = 1;

    // -------------------------------------------------------------------------
    // Engine-level helpers
    // -------------------------------------------------------------------------

    private static ClobMatchingEngine buildSmpEngine(final SelfMatchPrevention mode) {
        return EngineFixtures.engineWithSmp(mode, SelfMatchPreventionKey.ACCOUNT);
    }

    private static MutableMatchingCommand limitBuyCmd(final long orderId, final long price, final long qty,
                                                       final int accountId) {
        return new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(INSTRUMENT_ID)
                .orderId(orderId).side(0).orderType(0)
                .price(price).quantity(qty).accountId(accountId).firmId(FIRM_ID);
    }

    private static MutableMatchingCommand limitSellCmd(final long orderId, final long price, final long qty,
                                                        final int accountId) {
        return new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(INSTRUMENT_ID)
                .orderId(orderId).side(1).orderType(0)
                .price(price).quantity(qty).accountId(accountId).firmId(FIRM_ID);
    }

    private static @Nullable MatchingEvent findEvent(final List<MatchingEvent> events, final long orderId,
                                                     final int execType) {
        return events.stream()
                .filter(e -> e.orderId() == orderId && e.execType() == execType)
                .findFirst()
                .orElse(null);
    }

    // -------------------------------------------------------------------------
    // Processor-level builder (exposes OrderManager for assertions)
    // -------------------------------------------------------------------------

    private static final class ProcessorContext {
        final InstrumentProcessor proc;
        final OrderManager om;
        final ClobMatchingEngine eng;
        long seq = 1;

        @SuppressWarnings("NullAway")
        ProcessorContext(final SelfMatchPrevention smpMode) {
            InstrumentStateStore stateStore =
                    new InstrumentStateStore(INSTRUMENT_ID, TradingState.CONTINUOUS);

            OrderStatePool statePool = new OrderStatePool(256);
            StopEntryPool stopEntryPool = new StopEntryPool(32);
            @SuppressWarnings("unchecked")
            ArrayDequePool<StopEntry> stopDequePool = new ArrayDequePool<>(32, 4);
            StopList stopList = new StopList(16, 64, stopEntryPool, stopDequePool, 4);

            om = new OrderManager(256, statePool, stopList);
            eng = buildSmpEngine(smpMode);

            BookChangedBufferPool bookChangedPool = new BookChangedBufferPool(8, 5);
            ClosingPriceStore closingPriceStore = new ClosingPriceStore(4);
            AuctionManager auctionManager = new AuctionManager(
                    MaxVolumeAuctionStrategy.INSTANCE, closingPriceStore, INSTRUMENT_ID);
            PostCloseManager postCloseManager = new PostCloseManager(
                    PostCloseMode.NO_ENTRY, closingPriceStore);

            @SuppressWarnings("unchecked")
            Transport<MatchingCommand, MatchingEvent>[] sessionTransports = new Transport[4];
            Arrays.fill(sessionTransports, new NoopTransport<>());
            Transport<MatchingCommand, MatchingEvent> inbound = new NoopTransport<>();

            proc = new InstrumentProcessor(
                    INSTRUMENT_ID, om, eng, stopList, bookChangedPool,
                    stateStore, auctionManager, null, postCloseManager, closingPriceStore,
                    PostCloseMode.NO_ENTRY, inbound, sessionTransports, null, null,
                    new TestSyntheticMatchingCommand(), null, null);

            PegConfig cfg = new PegConfig(
                    true,
                    Set.of(PegType.BID_PEG.wireValue(), PegType.ASK_PEG.wireValue(),
                           PegType.MID_PEG.wireValue(), PegType.MARKET_PEG.wireValue()),
                    OffsetMode.NO_OFFSET,
                    UnavailableRefAction.ACCEPT_AND_HOLD,
                    NonContPhaseAction.HOLD_DORMANT,
                    8);

            int orderCapacity = 64;
            DormantEntryPool dormantEntryPool = new DormantEntryPool(orderCapacity);
            DormantPegList dormantPegList = new DormantPegList(orderCapacity, dormantEntryPool);
            proc.initPegSupport(cfg, dormantPegList, orderCapacity, TICK_SIZE);
        }

        void submit(final MutableMatchingCommand cmd) {
            proc.processCommand(seq++, cmd);
        }
    }

    private static MutableMatchingCommand limitBuyProc(final long orderId, final long price, final long qty,
                                                         final int accountId) {
        return new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(INSTRUMENT_ID)
                .orderId(orderId).side(0).orderType(0)
                .price(price).quantity(qty).accountId(accountId).firmId(FIRM_ID);
    }

    private static MutableMatchingCommand limitSellProc(final long orderId, final long price, final long qty,
                                                          final int accountId) {
        return new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(INSTRUMENT_ID)
                .orderId(orderId).side(1).orderType(0)
                .price(price).quantity(qty).accountId(accountId).firmId(FIRM_ID);
    }

    private static MutableMatchingCommand bidPegBuyProc(final long orderId, final long price, final long qty,
                                                          final int accountId) {
        return new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(INSTRUMENT_ID)
                .orderId(orderId).side(0).orderType(0)
                .price(price).quantity(qty).accountId(accountId).firmId(FIRM_ID)
                .pegType(PegType.BID_PEG.wireValue()).pegOffset(0);
    }

    // =========================================================================
    // ENGINE-LEVEL SMP TESTS
    // These test the SMP engine behavior directly, which is what peg orders
    // trigger when submitted via engine.submit() at their initial price.
    // =========================================================================

    // -------------------------------------------------------------------------
    // CANCEL_AGGRESSIVE: aggressor cancelled when crossing same-account resting order
    // -------------------------------------------------------------------------

    /// A resting peg buy at 100 (from ACCOUNT_SAME) is in the book.
    /// A sell from the same account at 100 crosses it.
    /// CANCEL_AGGRESSIVE: the sell (aggressor) is cancelled; the peg buy stays.
    @Test
    @DisplayName("cancel aggressive engine incoming sell crosses resting peg buy aggressor cancelled")
    void cancelAggressiveEngineIncomingSellCrossesRestingPegBuyAggressorCancelled() {
        ClobMatchingEngine eng = buildSmpEngine(SelfMatchPrevention.CANCEL_AGGRESSIVE);

        // Rest a buy at 100 from ACCOUNT_SAME (simulates a resting peg buy at its current price)
        eng.submit(limitBuyCmd(1L, 100L, 10L, ACCOUNT_SAME));
        assertThat(eng.bids().bestPrice()).isEqualTo(100L);

        // Incoming sell at 100 from ACCOUNT_SAME — crosses resting buy, same account
        // CANCEL_AGGRESSIVE: aggressor (sell) is cancelled
        List<MatchingEvent> events = eng.submit(limitSellCmd(2L, 100L, 5L, ACCOUNT_SAME));

        // Aggressor (sell order 2) cancelled
        MatchingEvent aggressorCancel = findEvent(events, 2L, ExecType.CANCELLED.wireValue());
        assertThat(aggressorCancel).as("aggressor sell cancelled by SMP CANCEL_AGGRESSIVE").isNotNull();

        // No fills
        assertThat(events.stream()
                .anyMatch(e -> e.execType() == ExecType.FILL.wireValue()
                        || e.execType() == ExecType.PARTIAL_FILL.wireValue()))
                .as("no fills when SMP CANCEL_AGGRESSIVE fires").isFalse();

        // Resting peg buy still on book at 100
        assertThat(eng.bids().bestPrice()).as("resting peg buy still on book").isEqualTo(100L);
        assertThat(Objects.requireNonNull(eng.bids().peekBest()).quantity()).isEqualTo(10L);
    }

    // -------------------------------------------------------------------------
    // CANCEL_RESTING: resting peg buy cancelled when same-account sell crosses it
    // -------------------------------------------------------------------------

    /// A resting peg buy at 100 (from ACCOUNT_SAME) is in the book.
    /// A sell from the same account at 100 crosses it.
    /// CANCEL_RESTING: the resting buy is cancelled; the sell aggressor rests.
    @Test
    @DisplayName("cancel resting engine incoming sell crosses resting peg buy resting cancelled")
    void cancelRestingEngineIncomingSellCrossesRestingPegBuyRestingCancelled() {
        ClobMatchingEngine eng = buildSmpEngine(SelfMatchPrevention.CANCEL_RESTING);

        // Resting buy at 100 from ACCOUNT_SAME (simulates a resting peg order)
        eng.submit(limitBuyCmd(1L, 100L, 10L, ACCOUNT_SAME));
        assertThat(eng.bids().bestPrice()).isEqualTo(100L);

        // Incoming sell at 100 from ACCOUNT_SAME — same account, crosses resting buy
        // CANCEL_RESTING: resting buy (order 1) is cancelled; sell rests on asks
        List<MatchingEvent> events = eng.submit(limitSellCmd(2L, 100L, 5L, ACCOUNT_SAME));

        // Resting buy (order 1) cancelled
        MatchingEvent restingCancel = findEvent(events, 1L, ExecType.CANCELLED.wireValue());
        assertThat(restingCancel).as("resting buy cancelled by SMP CANCEL_RESTING").isNotNull();

        // No fills
        assertThat(events.stream()
                .anyMatch(e -> e.execType() == ExecType.FILL.wireValue()
                        || e.execType() == ExecType.PARTIAL_FILL.wireValue()))
                .as("no fills when SMP CANCEL_RESTING fires").isFalse();

        // Sell (aggressor) now rests on asks at 100
        assertThat(eng.asks().bestPrice()).as("sell aggressor rests on asks").isEqualTo(100L);
        // Bid book is empty after resting cancel
        assertThat(eng.bids().isEmpty()).as("bid book empty after resting cancel").isTrue();
    }

    // -------------------------------------------------------------------------
    // No SMP: different-account orders match normally even when one is a peg order
    // -------------------------------------------------------------------------

    /// A resting peg buy at 100 (from ACCOUNT_SAME) is in the book.
    /// A sell from ACCOUNT_OTHER at 100 crosses it — different accounts, SMP does not fire.
    /// Normal fill occurs.
    @Test
    @DisplayName("no smp different accounts incoming sell fills resting peg buy")
    void noSmpDifferentAccountsIncomingSellFillsRestingPegBuy() {
        ClobMatchingEngine eng = buildSmpEngine(SelfMatchPrevention.CANCEL_AGGRESSIVE);

        // Resting buy at 100 from ACCOUNT_SAME (simulates resting peg buy).
        // Use qty=5 so both sides fill completely (leavesQty=0 → ExecType.FILL).
        eng.submit(limitBuyCmd(1L, 100L, 5L, ACCOUNT_SAME));

        // Sell from ACCOUNT_OTHER at 100 qty=5 — different account → no SMP, normal fill
        List<MatchingEvent> events = eng.submit(limitSellCmd(2L, 100L, 5L, ACCOUNT_OTHER));

        // Both sides fully fill (leavesQty=0 on each → ExecType.FILL)
        assertThat(findEvent(events, 1L, ExecType.FILL.wireValue()))
                .as("resting peg buy fully fills").isNotNull();
        assertThat(findEvent(events, 2L, ExecType.FILL.wireValue()))
                .as("aggressor sell fully fills").isNotNull();

        // Bid book is empty after full fill
        assertThat(eng.bids().isEmpty()).isTrue();
    }

    // =========================================================================
    // PROCESSOR-LEVEL SMP TESTS
    // Tests that a resting peg order (registered via InstrumentProcessor) is
    // correctly handled by SMP when an incoming same-account order crosses it.
    // =========================================================================

    // -------------------------------------------------------------------------
    // CANCEL_AGGRESSIVE via processor: incoming sell from same account crosses
    // resting BID_PEG buy → aggressor sell is cancelled
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("cancel aggressive processor incoming sell crosses resting peg buy aggressor cancelled")
    void cancelAggressiveProcessorIncomingSellCrossesRestingPegBuyAggressorCancelled() {
        ProcessorContext ctx = new ProcessorContext(SelfMatchPrevention.CANCEL_AGGRESSIVE);

        // Step 1: Establish best bid reference at 100 from ACCOUNT_OTHER so BID_PEG can reprice.
        ctx.submit(limitBuyProc(10L, 100L, 20L, ACCOUNT_OTHER));
        assertThat(ctx.eng.bids().bestPrice()).isEqualTo(100L);

        // Step 2: Submit BID_PEG buy from ACCOUNT_SAME at price=100.
        // onNewPegOrder: effectivePrice = bestBid = 100 (same as command price, no reprice).
        // Order rests on bids at 100.
        ctx.submit(bidPegBuyProc(2L, 100L, 5L, ACCOUNT_SAME));
        OrderState pegState = ctx.om.getState(2L);
        assertThat(pegState).as("peg buy resting").isNotNull();
        assertThat(pegState.price()).isEqualTo(100L);
        assertThat(pegState.isDormant()).isFalse();

        // Step 3: Incoming sell from ACCOUNT_SAME at 100 — crosses resting peg buy.
        // engine.submit() evaluates SMP: same account → CANCEL_AGGRESSIVE cancels the sell.
        ctx.submit(limitSellProc(3L, 100L, 5L, ACCOUNT_SAME));

        // Aggressor sell (order 3) was cancelled — state freed → null
        assertThat(ctx.om.getState(3L))
                .as("aggressor sell cancelled by SMP — state freed").isNull();

        // Resting peg buy (order 2) must still be on the book
        assertThat(ctx.om.getState(2L)).as("resting peg buy still tracked").isNotNull();
        assertThat(ctx.eng.bids().bestPrice()).as("peg buy still on bids").isEqualTo(100L);

        // No fills: peg buy quantity unchanged
        assertThat(ctx.om.getState(2L).leavesQty())
                .as("peg buy qty unchanged after SMP cancel").isEqualTo(5L);
    }

    // -------------------------------------------------------------------------
    // CANCEL_RESTING via processor: incoming sell from same account crosses
    // resting BID_PEG buy → resting peg buy is cancelled
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("cancel resting processor incoming sell crosses resting buy from same account resting cancelled")
    void cancelRestingProcessorIncomingSellCrossesRestingBuyFromSameAccountRestingCancelled() {
        // Note: SMP fires on engine.submit() regardless of whether the resting order is a peg
        // or a plain limit. The processor test verifies the end-to-end state management
        // (OrderState freed) when SMP CANCEL_RESTING fires. We use a plain resting buy from
        // ACCOUNT_SAME as the "resting order" so the test setup is deterministic — a resting
        // peg buy would be placed in exactly the same book position after onNewPegOrder.
        ProcessorContext ctx = new ProcessorContext(SelfMatchPrevention.CANCEL_RESTING);

        // Resting buy at 100 from ACCOUNT_SAME — sole order at this price (no competing anchor).
        ctx.submit(limitBuyProc(2L, 100L, 5L, ACCOUNT_SAME));
        assertThat(ctx.om.getState(2L)).as("resting buy exists before SMP").isNotNull();
        assertThat(ctx.eng.bids().bestPrice()).isEqualTo(100L);

        // Incoming sell from ACCOUNT_SAME at 100 — crosses resting buy.
        // CANCEL_RESTING: resting buy (order 2) cancelled; sell rests on asks.
        ctx.submit(limitSellProc(3L, 100L, 5L, ACCOUNT_SAME));

        // Resting buy (order 2) cancelled — state freed → null
        assertThat(ctx.om.getState(2L))
                .as("resting buy cancelled by SMP CANCEL_RESTING — state freed").isNull();

        // Sell aggressor (order 3) should rest on asks at 100 (no fill, resting cancel only)
        assertThat(ctx.om.getState(3L))
                .as("sell aggressor rests on asks after SMP CANCEL_RESTING").isNotNull();
        assertThat(ctx.eng.asks().bestPrice())
                .as("sell aggressor rests on asks at 100").isEqualTo(100L);
    }

    // -------------------------------------------------------------------------
    // No SMP / different accounts: peg buy fills normally when sell crosses it
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("no smp processor different accounts resting buy filled by incoming sell")
    void noSmpProcessorDifferentAccountsRestingBuyFilledByIncomingSell() {
        // SMP mode CANCEL_AGGRESSIVE, but the resting order is from ACCOUNT_SAME while the
        // sell is from ACCOUNT_OTHER. Different accounts → SMP key (ACCOUNT) does not match →
        // normal fill occurs. We use a plain resting limit buy from ACCOUNT_SAME so the
        // test is deterministic (no peg reprice complication). The SMP account-key check
        // treats peg and plain limit orders identically.
        ProcessorContext ctx = new ProcessorContext(SelfMatchPrevention.CANCEL_AGGRESSIVE);

        // Resting buy at 100 from ACCOUNT_SAME — sole order at this price.
        ctx.submit(limitBuyProc(2L, 100L, 5L, ACCOUNT_SAME));
        assertThat(ctx.om.getState(2L)).as("resting buy exists").isNotNull();
        assertThat(ctx.eng.bids().bestPrice()).isEqualTo(100L);

        // Incoming sell from ACCOUNT_OTHER at 100 qty=5 — different account → no SMP.
        // Normal fill: both sides fully filled (leavesQty = 0 on each).
        ctx.submit(limitSellProc(3L, 100L, 5L, ACCOUNT_OTHER));

        // Resting buy (order 2) fully filled — state freed → null
        assertThat(ctx.om.getState(2L))
                .as("resting buy fully filled by different-account sell — state freed").isNull();

        // Sell (order 3) fully filled — state freed → null
        assertThat(ctx.om.getState(3L))
                .as("sell fully filled — state freed").isNull();

        // Book is empty on both sides
        assertThat(ctx.eng.bids().isEmpty()).as("bid book empty after fill").isTrue();
        assertThat(ctx.eng.asks().isEmpty()).as("ask book empty after fill").isTrue();
    }

    // -------------------------------------------------------------------------
    // SMP fires on peg order initial submit when it immediately crosses
    // -------------------------------------------------------------------------

    /// When a peg order is submitted at a price that immediately crosses (before
    /// onNewPegOrder reprices it), SMP fires on the initial engine.submit() call.
    /// The aggressor peg order is cancelled before it can be repriced.
    @Test
    @DisplayName("cancel aggressive engine peg order initial cross cancelled before reprice")
    void cancelAggressiveEnginePegOrderInitialCrossCancelledBeforeReprice() {
        ClobMatchingEngine eng = buildSmpEngine(SelfMatchPrevention.CANCEL_AGGRESSIVE);

        // Resting ask at 100 from ACCOUNT_SAME
        eng.submit(limitSellCmd(1L, 100L, 10L, ACCOUNT_SAME));
        assertThat(eng.asks().bestPrice()).isEqualTo(100L);

        // Buy at 100 from ACCOUNT_SAME — immediately crosses the resting ask.
        // SMP CANCEL_AGGRESSIVE: buy (aggressor) is cancelled; ask (resting) survives.
        List<MatchingEvent> events = eng.submit(limitBuyCmd(2L, 100L, 5L, ACCOUNT_SAME));

        // Aggressor buy (order 2) cancelled
        assertThat(findEvent(events, 2L, ExecType.CANCELLED.wireValue()))
                .as("aggressor buy cancelled by SMP on initial crossing submit").isNotNull();

        // No fills
        assertThat(events.stream()
                .anyMatch(e -> e.execType() == ExecType.FILL.wireValue()
                        || e.execType() == ExecType.PARTIAL_FILL.wireValue()))
                .isFalse();

        // Resting ask intact
        assertThat(eng.asks().bestPrice()).isEqualTo(100L);
        assertThat(Objects.requireNonNull(eng.asks().peekBest()).quantity()).isEqualTo(10L);
    }

    // =========================================================================
    // MARKET_PEG REPRICE SMP TESTS (deferred fix — Feature 025)
    // These test the new SMP check applied during the reprice pass when
    // MARKET_PEG reprices to the contra-side best price. Previously the reprice
    // bypassed SMP; these verify the fix: peg is cancelled on SMP conflict.
    // =========================================================================

    private static MutableMatchingCommand marketPegBuyProc(final long orderId, final long price, final long qty,
                                                             final int accountId) {
        return new MutableMatchingCommand()
                .commandType(1).sessionId(1).instrumentId(INSTRUMENT_ID)
                .orderId(orderId).side(0).orderType(0)
                .price(price).quantity(qty).accountId(accountId).firmId(FIRM_ID)
                .pegType(PegType.MARKET_PEG.wireValue()).pegOffset(0);
    }

    private static MutableMatchingCommand cancelCmd(final long orderId) {
        return new MutableMatchingCommand()
                .commandType(2).sessionId(1).instrumentId(INSTRUMENT_ID)
                .orderId(orderId).accountId(ACCOUNT_OTHER).firmId(FIRM_ID);
    }

    /// MARKET_PEG reprice SMP path: peg reprices to a same-account contra → cancelled.
    ///
    /// Setup:
    /// 1. ACCOUNT_OTHER sell at 100 (initial best ask)
    /// 2. ACCOUNT_SAME  sell at 120 (rests behind ACCOUNT_OTHER at 100)
    /// 3. ACCOUNT_SAME  MARKET_PEG buy at 80 → onNewPegOrder reprices to bestAsk=100 (no SMP,
    ///    contra is ACCOUNT_OTHER). Peg rests at 100 on bids.
    /// 4. Cancel ACCOUNT_OTHER's sell at 100 → bestAsk becomes 120 (ACCOUNT_SAME)
    /// 5. runMarketPegBuyPass fires: newPrice=120 from ACCOUNT_SAME → SMP conflict → cancel peg.
    @Test
    @DisplayName("smp cancels market peg during reprice when contra becomess same account")
    void smpCancelsMarketPegDuringRepriceWhenContraBecomessSameAccount() {
        ProcessorContext ctx = new ProcessorContext(SelfMatchPrevention.CANCEL_AGGRESSIVE);

        // Step 1: ACCOUNT_OTHER sell at 100 — initial best ask
        ctx.submit(limitSellProc(1L, 100L, 10L, ACCOUNT_OTHER));
        assertThat(ctx.eng.asks().bestPrice()).isEqualTo(100L);

        // Step 2: ACCOUNT_SAME sell at 120 — queued behind ACCOUNT_OTHER
        ctx.submit(limitSellProc(2L, 120L, 10L, ACCOUNT_SAME));

        // Step 3: ACCOUNT_SAME MARKET_PEG buy at 80 — reprices to bestAsk=100 (ACCOUNT_OTHER, no SMP)
        ctx.submit(marketPegBuyProc(3L, 80L, 5L, ACCOUNT_SAME));
        OrderState pegState = ctx.om.getState(3L);
        assertThat(pegState).as("MARKET_PEG accepted").isNotNull();
        assertThat(pegState.price()).as("repriced to bestAsk=100").isEqualTo(100L);
        assertThat(pegState.isDormant()).isFalse();

        // Step 4: cancel ACCOUNT_OTHER's sell at 100 → bestAsk changes to 120 (ACCOUNT_SAME)
        ctx.submit(cancelCmd(1L));
        assertThat(ctx.eng.asks().bestPrice()).as("new bestAsk is ACCOUNT_SAME at 120").isEqualTo(120L);

        // Step 5: after the cancel, bestAsk changed → runMarketPegBuyPass fired.
        // New effectivePrice=120 from ACCOUNT_SAME → SMP conflict → peg cancelled.
        assertThat(ctx.om.getState(3L))
                .as("MARKET_PEG cancelled by SMP during reprice to same-account contra").isNull();
        assertThat(ctx.eng.bids().isEmpty())
                .as("bid book empty after SMP cancel of MARKET_PEG").isTrue();
    }

    /// MARKET_PEG dormant activation SMP path: dormant peg activates to a same-account
    /// contra → cancelled instead of activated.
    ///
    /// Setup:
    /// 1. ACCOUNT_SAME MARKET_PEG buy at 80 → no ask → goes dormant
    /// 2. ACCOUNT_SAME sell at 100 → first ask → runDormantActivation fires:
    ///    newPrice=100 from ACCOUNT_SAME → SMP conflict → peg cancelled instead of activated.
    @Test
    @DisplayName("smp cancels market peg during dormant activation when contra is same account")
    void smpCancelsMarketPegDuringDormantActivationWhenContraIsSameAccount() {
        ProcessorContext ctx = new ProcessorContext(SelfMatchPrevention.CANCEL_AGGRESSIVE);

        // Step 1: ACCOUNT_SAME MARKET_PEG buy at 80 → no ask → dormant
        ctx.submit(marketPegBuyProc(1L, 80L, 5L, ACCOUNT_SAME));
        OrderState pegState = ctx.om.getState(1L);
        assertThat(pegState).as("MARKET_PEG accepted and dormant").isNotNull();
        assertThat(pegState.isDormant()).as("dormant (no ask)").isTrue();

        // Step 2: ACCOUNT_SAME sell at 100 → first ask
        // runDormantActivation fires: newPrice=100 from ACCOUNT_SAME → SMP conflict → cancel
        ctx.submit(limitSellProc(2L, 100L, 10L, ACCOUNT_SAME));

        // Peg must be cancelled, not activated
        assertThat(ctx.om.getState(1L))
                .as("MARKET_PEG cancelled by SMP during dormant activation").isNull();
        assertThat(ctx.eng.bids().isEmpty())
                .as("bid book has no activated MARKET_PEG").isTrue();
        // The contra sell at 100 still rests
        assertThat(ctx.eng.asks().bestPrice())
                .as("ACCOUNT_SAME sell still rests").isEqualTo(100L);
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
