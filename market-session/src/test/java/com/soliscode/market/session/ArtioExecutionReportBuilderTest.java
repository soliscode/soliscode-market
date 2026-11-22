/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.Objects;

import org.assertj.core.data.Offset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.session.artiogen.builder.ExecutionReportEncoder;
import com.soliscode.market.session.artiogen.decoder.ExecutionReportDecoder;
import com.soliscode.market.session.fixoe.MutableOeExecReportView;

import static org.assertj.core.api.Assertions.assertThat;

/// Mirror of [ExecutionReportBuilderTest] — verifies the Artio sibling
/// produces the same `ExecutionReport (35=8)` field shape as the QFJ
/// builder. Every scenario in the QFJ-side test has a matching
/// scenario here.
@Tag("unit")
class ArtioExecutionReportBuilderTest {

    private static final long PX_1 = PriceScale.UNIT;
    private static final long PX_1_5 = PriceScale.parse("1.5");
    private static final long PX_2 = 2L * PriceScale.UNIT;
    private static final long PX_9_5 = PriceScale.parse("9.5");

    private ArtioExecutionReportBuilder builder;
    private DuplicateEventFilter filter;
    private LastTradePriceCache lastTradePriceCache;

    @BeforeEach
    void setUp() {
        filter = new DuplicateEventFilter(2);
        InMemoryInstrumentService instrumentService = new InMemoryInstrumentService();
        instrumentService.applyInstrumentCreated(
                new Instrument(1, "AAPL", PriceScale.parse("0.01"), 0, 0, 1, 0, TradingMode.ORDER,
                        0, 0, false, null, 0, 0, false, false, "DEFAULT", 0, 0),
                Principal.SYSTEM);
        lastTradePriceCache = new LastTradePriceCache(16);
        builder = new ArtioExecutionReportBuilder(
                new ExecIdGenerator(0), filter, instrumentService, lastTradePriceCache);
    }

    private MatchingEvent event(final int execType, final long fillPx, final long fillQty, final long leavesQty,
                                final long seqNo) {
        return event(execType, fillPx, fillQty, leavesQty, seqNo, false);
    }

    /// An event, marked (T-0387) or not as a fill made by the cancel/replace being applied.
    private MatchingEvent event(final int execType, final long fillPx, final long fillQty, final long leavesQty,
                                final long seqNo, final boolean replaceFill) {
        return new MatchingEvent() {
            @Override public int eventType() { return 1; }
            @Override public long orderId() { return (1L << 48) | 1L; }
            @Override public int execType() { return execType; }
            @Override public long fillPrice() { return fillPx; }
            @Override public long fillQuantity() { return fillQty; }
            @Override public long leavesQuantity() { return leavesQty; }
            @Override public long cumulativeQuantity() { return 0L; }
            @Override public long eventSeqNo() { return seqNo; }
            @Override public long receiptTimestampNs() { return 0L; }
            @Override public long executionTimestampNs() { return 0L; }
            @Override public String clOrdId() { return "ORD-001"; }
            @Override public boolean isReplaceFill() { return replaceFill; }
        };
    }

    private MutableOrderContext makeCtx() {
        OrderContext immutable = new OrderContext(
                (1L << 48) | 1L, "ORD-001", 1, 1, 0, 0, 0,
                PX_1, 100L, 0L, 0L, 0, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        return new MutableOrderContext(immutable, "AAPL", "ACC1");
    }

    private ExecutionReportDecoder decode(final ExecutionReportEncoder encoder) {
        ArtioOutboundTestSupport.EncodedFrame frame = ArtioOutboundTestSupport.encode(encoder);
        ExecutionReportDecoder decoder = new ExecutionReportDecoder();
        decoder.decode(frame.ascii(), frame.offset(), frame.length());
        return decoder;
    }

    // --- ExecType mapping ---

    @Test
    @DisplayName("should map sbe new to fix exec type 0")
    void shouldMapSbeNewToFixExecType0() {
        ExecutionReportEncoder encoder = Objects.requireNonNull(
                builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 1), makeCtx(), 0));
        assertThat(decode(encoder).execType()).isEqualTo('0');
    }

    @Test
    @DisplayName("should map sbe partial fill to fix exec type f")
    void shouldMapSbePartialFillToFixExecTypeF() {
        ExecutionReportEncoder encoder = Objects.requireNonNull(
                builder.build(event(ExecType.PARTIAL_FILL.wireValue(), PX_1, 50, 50, 2), makeCtx(), 0));
        assertThat(decode(encoder).execType()).isEqualTo('F');
    }

    @Test
    @DisplayName("should map sbe fill to fix exec type f")
    void shouldMapSbeFillToFixExecTypeF() {
        ExecutionReportEncoder encoder = Objects.requireNonNull(
                builder.build(event(ExecType.FILL.wireValue(), PX_1, 100, 0, 3), makeCtx(), 0));
        assertThat(decode(encoder).execType()).isEqualTo('F');
    }

    @Test
    @DisplayName("should map sbe cancelled to fix exec type 4")
    void shouldMapSbeCancelledToFixExecType4() {
        ExecutionReportEncoder encoder = Objects.requireNonNull(
                builder.build(event(ExecType.CANCELLED.wireValue(), 0, 0, 0, 4), makeCtx(), 0));
        assertThat(decode(encoder).execType()).isEqualTo('4');
    }

    @Test
    @DisplayName("should map sbe rejected to fix exec type 8")
    void shouldMapSbeRejectedToFixExecType8() {
        ExecutionReportEncoder encoder = Objects.requireNonNull(
                builder.build(event(ExecType.REJECTED.wireValue(), 0, 0, 0, 5), makeCtx(), 0));
        assertThat(decode(encoder).execType()).isEqualTo('8');
    }

    @Test
    @DisplayName("should map sbe replace to fix exec type 5")
    void shouldMapSbeReplaceToFixExecType5() {
        ExecutionReportEncoder encoder = Objects.requireNonNull(
                builder.build(event(ExecType.REPLACE.wireValue(), 0, 0, 50, 6), makeCtx(), 0));
        assertThat(decode(encoder).execType()).isEqualTo('5');
    }

    @Test
    @DisplayName("should map sbe expired to fix exec type c")
    void shouldMapSbeExpiredToFixExecTypeC() {
        ExecutionReportEncoder encoder = Objects.requireNonNull(
                builder.build(event(ExecType.EXPIRED.wireValue(), 0, 0, 0, 7), makeCtx(), 0));
        assertThat(decode(encoder).execType()).isEqualTo('C');
    }

    @Test
    @DisplayName("should emit handl inst as char 1")
    void shouldEmitHandlInstAsChar1() {
        ExecutionReportEncoder encoder = Objects.requireNonNull(
                builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 26), makeCtx(), 0));
        assertThat(decode(encoder).handlInst()).isEqualTo('1');
    }

    // --- OrdStatus derivation ---

    @Test
    @DisplayName("should derive ord status filled when leaves qty zero and fill")
    void shouldDeriveOrdStatusFilledWhenLeavesQtyZeroAndFill() {
        ExecutionReportEncoder encoder = Objects.requireNonNull(
                builder.build(event(ExecType.FILL.wireValue(), PX_1, 100, 0, 8), makeCtx(), 0));
        assertThat(decode(encoder).ordStatus()).isEqualTo('2');
    }

    @Test
    @DisplayName("should derive ord status partially filled when leaves qty positive")
    void shouldDeriveOrdStatusPartiallyFilledWhenLeavesQtyPositive() {
        ExecutionReportEncoder encoder = Objects.requireNonNull(
                builder.build(event(ExecType.PARTIAL_FILL.wireValue(), PX_1, 50, 50, 9), makeCtx(), 0));
        assertThat(decode(encoder).ordStatus()).isEqualTo('1');
    }

    // --- Fill tracking ---

    @Test
    @DisplayName("should update cum qty when fill received")
    void shouldUpdateCumQtyWhenFillReceived() {
        MutableOrderContext ctx = makeCtx();
        builder.build(event(ExecType.PARTIAL_FILL.wireValue(), PX_1, 50, 50, 10), ctx, 0);
        assertThat(ctx.cumQty()).isEqualTo(50);
    }

    @Test
    @DisplayName("should update cum notional when fill received")
    void shouldUpdateCumNotionalWhenFillReceived() {
        MutableOrderContext ctx = makeCtx();
        builder.build(event(ExecType.PARTIAL_FILL.wireValue(), PX_1, 10, 90, 11), ctx, 0);
        assertThat(ctx.averagePrice()).isEqualTo(PX_1);
    }

    @Test
    @DisplayName("should compute avg px from cum notional and cum qty")
    void shouldComputeAvgPxFromCumNotionalAndCumQty() {
        MutableOrderContext ctx = makeCtx();
        builder.build(event(ExecType.PARTIAL_FILL.wireValue(), PX_1, 50, 50, 12), ctx, 0);
        ExecutionReportEncoder encoder = Objects.requireNonNull(
                builder.build(event(ExecType.FILL.wireValue(), PX_2, 50, 0, 13), ctx, 0));
        double avgPx = decode(encoder).avgPx().toDouble();
        assertThat(avgPx).isCloseTo(1.5, Offset.offset(0.001));
    }

    @Test
    @DisplayName("should set avg px zero when no fill")
    void shouldSetAvgPxZeroWhenNoFill() {
        MutableOrderContext ctx = makeCtx();
        ExecutionReportEncoder encoder = Objects.requireNonNull(
                builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 14), ctx, 0));
        assertThat(decode(encoder).avgPx().toDouble()).isEqualTo(0.0);
    }

    // --- Fill price tags ---

    @Test
    @DisplayName("should set last px and last qty when fill event")
    void shouldSetLastPxAndLastQtyWhenFillEvent() {
        ExecutionReportEncoder encoder = Objects.requireNonNull(
                builder.build(event(ExecType.FILL.wireValue(), PX_1_5, 100, 0, 15), makeCtx(), 0));
        ExecutionReportDecoder decoder = decode(encoder);
        assertThat(decoder.hasLastPx()).isTrue();
        assertThat(decoder.hasLastQty()).isTrue();
    }

    // --- ClOrdId and OrderId population ---

    @Test
    @DisplayName("should populate cl ord id from order context")
    void shouldPopulateClOrdIdFromOrderContext() {
        ExecutionReportEncoder encoder = Objects.requireNonNull(
                builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 16), makeCtx(), 0));
        assertThat(decode(encoder).clOrdIDAsString()).isEqualTo("ORD-001");
    }

    @Test
    @DisplayName("should populate order id as decimal string")
    void shouldPopulateOrderIdAsDecimalString() {
        long orderId = (1L << 48) | 1L;
        ExecutionReportEncoder encoder = Objects.requireNonNull(
                builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 17), makeCtx(), 0));
        assertThat(decode(encoder).orderIDAsString()).isEqualTo(Long.toString(orderId));
    }

    // --- PendingReplace clearing ---

    @Test
    @DisplayName("should clear pending replace flag when resolution event")
    void shouldClearPendingReplaceFlagWhenResolutionEvent() {
        MutableOrderContext ctx = makeCtx();
        ctx.setPendingReplace(true);
        builder.build(event(ExecType.CANCELLED.wireValue(), 0, 0, 0, 18), ctx, 0);
        assertThat(ctx.isPendingReplace()).isFalse();
    }

    @Test
    @DisplayName("should not clear pending replace when partial fill")
    void shouldNotClearPendingReplaceWhenPartialFill() {
        MutableOrderContext ctx = makeCtx();
        ctx.setPendingReplace(true);
        builder.build(event(ExecType.PARTIAL_FILL.wireValue(), PX_1, 50, 50, 19), ctx, 0);
        assertThat(ctx.isPendingReplace()).isTrue();
    }

    // --- Duplicate event filter ---

    @Test
    @DisplayName("should return null when duplicate event filter rejects")
    void shouldReturnNullWhenDuplicateEventFilterRejects() {
        MutableOrderContext ctx = makeCtx();
        builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 20), ctx, 0);
        ExecutionReportEncoder dup = builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 20), ctx, 0);
        assertThat(dup).isNull();
    }

    // --- Last trade price cache feed ---

    @Test
    @DisplayName("should feed last trade price when fill occurs")
    void shouldFeedLastTradePriceWhenFillOccurs() {
        builder.build(event(ExecType.FILL.wireValue(), PX_1_5, 100, 0, 21), makeCtx(), 0);
        assertThat(lastTradePriceCache.getLastPrice(1)).isEqualTo(PX_1_5);
    }

    // --- OTR monitor ---

    @Test
    @DisplayName("should record trade on otr monitor when fill")
    void shouldRecordTradeOnOtrMonitorWhenFill() {
        OrderToTradeMonitor otr = new OrderToTradeMonitor(300);
        builder.setSessionRateLimitCtx(new SessionRateLimitContext("S",
                SessionThrottleSettings.ofVenue(RateLimitSettings.withDefaults(true)), otr));
        builder.build(event(ExecType.FILL.wireValue(), PX_1, 100, 0, 22), makeCtx(), 0);
        assertThat(otr.currentRatio()).isLessThan(Double.POSITIVE_INFINITY);
    }

    @Test
    @DisplayName("should not record trade when new event")
    void shouldNotRecordTradeWhenNewEvent() {
        OrderToTradeMonitor otr = new OrderToTradeMonitor(300);
        builder.setSessionRateLimitCtx(new SessionRateLimitContext("S",
                SessionThrottleSettings.ofVenue(RateLimitSettings.withDefaults(true)), otr));
        builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 23), makeCtx(), 0);
        assertThat(otr.currentRatio()).isEqualTo(0.0);
    }

    // --- Account tag ---

    @Test
    @DisplayName("should include account tag when account present")
    void shouldIncludeAccountTagWhenAccountPresent() {
        ExecutionReportEncoder encoder = Objects.requireNonNull(
                builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 24), makeCtx(), 0));
        assertThat(decode(encoder).accountAsString()).isEqualTo("ACC1");
    }

    @Test
    @DisplayName("should omit account tag when account absent")
    void shouldOmitAccountTagWhenAccountAbsent() {
        OrderContext immutable = new OrderContext(
                (1L << 48) | 1L, "ORD-001", 1, 1, 0, 0, 0,
                PX_1, 100L, 0L, 0L, 0, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        MutableOrderContext ctx = new MutableOrderContext(immutable, "AAPL", null);
        ExecutionReportEncoder encoder = Objects.requireNonNull(
                builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 25), ctx, 0));
        assertThat(decode(encoder).hasAccount()).isFalse();
    }

    // --- OrdType, OrderQty, Price, TimeInForce, TransactTime ---

    @Test
    @DisplayName("should emit ord type limit order as char 2")
    void shouldEmitOrdTypeLimitOrderAsChar2() {
        ExecutionReportEncoder encoder = Objects.requireNonNull(
                builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 30), makeCtx(), 0));
        assertThat(decode(encoder).ordType()).isEqualTo('2');
    }

    @Test
    @DisplayName("should emit ord type market order as char 1")
    void shouldEmitOrdTypeMarketOrderAsChar1() {
        OrderContext immutable = new OrderContext(
                (1L << 48) | 1L, "ORD-MKT", 1, 1, 0, /*orderType=Market*/1, 0,
                0L, 100L, 0L, 0L, 0, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        MutableOrderContext ctx = new MutableOrderContext(immutable, "AAPL", null);
        ExecutionReportEncoder encoder = Objects.requireNonNull(
                builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 31), ctx, 0));
        assertThat(decode(encoder).ordType()).isEqualTo('1');
    }

    @Test
    @DisplayName("should emit order qty")
    void shouldEmitOrderQty() {
        ExecutionReportEncoder encoder = Objects.requireNonNull(
                builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 32), makeCtx(), 0));
        assertThat(decode(encoder).orderQty().toDouble()).isEqualTo(100.0);
    }

    @Test
    @DisplayName("should emit price when limit order")
    void shouldEmitPriceWhenLimitOrder() {
        ExecutionReportEncoder encoder = Objects.requireNonNull(
                builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 33), makeCtx(), 0));
        ExecutionReportDecoder decoder = decode(encoder);
        assertThat(decoder.hasPrice()).isTrue();
        assertThat(decoder.price().toDouble()).isCloseTo(1.0, Offset.offset(0.0001));
    }

    @Test
    @DisplayName("should omit price when market order")
    void shouldOmitPriceWhenMarketOrder() {
        OrderContext immutable = new OrderContext(
                (1L << 48) | 1L, "ORD-MKT2", 1, 1, 0, 1, 0,
                0L, 100L, 0L, 0L, 0, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        MutableOrderContext ctx = new MutableOrderContext(immutable, "AAPL", null);
        ExecutionReportEncoder encoder = Objects.requireNonNull(
                builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 34), ctx, 0));
        assertThat(decode(encoder).hasPrice()).isFalse();
    }

    @Test
    @DisplayName("should emit time in force from order context")
    void shouldEmitTimeInForceFromOrderContext() {
        // timeInForce=0 (DAY) in makeCtx() → FIX char '0'
        ExecutionReportEncoder encoder = Objects.requireNonNull(
                builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 35), makeCtx(), 0));
        assertThat(decode(encoder).timeInForce()).isEqualTo('0');
    }

    @Test
    @DisplayName("should emit transact time")
    void shouldEmitTransactTime() {
        ExecutionReportEncoder encoder = Objects.requireNonNull(
                builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 36), makeCtx(), 0));
        assertThat(decode(encoder).hasTransactTime()).isTrue();
    }

    // --- OrigClOrdID on Replace ---

    @Test
    @DisplayName("should emit orig cl ord id on replace")
    void shouldEmitOrigClOrdIdOnReplace() {
        MutableOrderContext ctx = makeCtx();    // initial clOrdId = "ORD-001"
        ctx.updateClOrdId("ORD-002");           // saves "ORD-001" as prevClOrdId
        ExecutionReportEncoder encoder = Objects.requireNonNull(
                builder.build(event(ExecType.REPLACE.wireValue(), 0, 0, 100, 37), ctx, 0));
        ExecutionReportDecoder decoder = decode(encoder);
        assertThat(decoder.origClOrdIDAsString()).isEqualTo("ORD-001");
        assertThat(decoder.clOrdIDAsString()).isEqualTo("ORD-002");
    }

    @Test
    @DisplayName("should not emit orig cl ord id on new")
    void shouldNotEmitOrigClOrdIdOnNew() {
        ExecutionReportEncoder encoder = Objects.requireNonNull(
                builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 38), makeCtx(), 0));
        assertThat(decode(encoder).hasOrigClOrdID()).isFalse();
    }

    // --- T-0378: an acknowledgement while a cancel or replace is pending ---

    /// Puts a cancel (or cancel/replace) for the order in flight, as the translator does when it
    /// accepts the request before matching has acknowledged the order.
    private static MutableOrderContext withPendingRequest(final MutableOrderContext ctx,
                                                          final boolean cancelReplace,
                                                          final String requestClOrdId) {
        ctx.beginRequest(cancelReplace, requestClOrdId);
        ctx.updateClOrdId(requestClOrdId);
        if (cancelReplace) {
            ctx.setPendingReplace(true);
        } else {
            ctx.setCancelRequested(true);
        }
        return ctx;
    }

    @Test
    @DisplayName("an acknowledgement with a cancel pending carries the order's own ClOrdID, the cancel's confirmation "
            + "the cancel's")
    void acknowledgementWithACancelPendingCarriesTheOrdersOwnClOrdId() {
        MutableOrderContext ctx = withPendingRequest(makeCtx(), false, "CXL-1");

        ExecutionReportDecoder ack = decode(Objects.requireNonNull(
                builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 60), ctx, 0)));
        assertThat(ack.execType()).isEqualTo('0');
        assertThat(ack.clOrdIDAsString()).isEqualTo("ORD-001");
        assertThat(ack.hasOrigClOrdID()).isFalse();

        ExecutionReportDecoder confirmation = decode(Objects.requireNonNull(
                builder.build(event(ExecType.CANCELLED.wireValue(), 0, 0, 0, 61), ctx, 0)));
        assertThat(confirmation.execType()).isEqualTo('4');
        assertThat(confirmation.clOrdIDAsString()).isEqualTo("CXL-1");
        assertThat(confirmation.origClOrdIDAsString()).isEqualTo("ORD-001");
    }

    @Test
    @DisplayName("a stop's trigger report with a cancel pending carries the order's own ClOrdID, as its ack")
    void stopTriggerReportWithACancelPendingCarriesTheOrdersOwnClOrdId() {
        MutableOrderContext ctx = makeCtx();
        ExecutionReportDecoder ack = decode(Objects.requireNonNull(
                builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 67), ctx, 0)));
        assertThat(ack.clOrdIDAsString()).isEqualTo("ORD-001");
        withPendingRequest(ctx, false, "CXL-1");

        ExecutionReportDecoder trigger = decode(Objects.requireNonNull(
                builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 68), ctx, 0)));
        assertThat(trigger.execType()).isEqualTo('0');
        assertThat(trigger.clOrdIDAsString()).isEqualTo("ORD-001");
        assertThat(trigger.hasOrigClOrdID()).isFalse();

        ExecutionReportDecoder confirmation = decode(Objects.requireNonNull(
                builder.build(event(ExecType.CANCELLED.wireValue(), 0, 0, 0, 69), ctx, 0)));
        assertThat(confirmation.clOrdIDAsString()).isEqualTo("CXL-1");
        assertThat(confirmation.origClOrdIDAsString()).isEqualTo("ORD-001");
    }

    @Test
    @DisplayName("an acknowledgement with a replace pending carries the order's own ClOrdID, the replace's "
            + "confirmation the replace's")
    void acknowledgementWithAReplacePendingCarriesTheOrdersOwnClOrdId() {
        MutableOrderContext ctx = withPendingRequest(makeCtx(), true, "RPL-1");

        ExecutionReportDecoder ack = decode(Objects.requireNonNull(
                builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 62), ctx, 0)));
        assertThat(ack.clOrdIDAsString()).isEqualTo("ORD-001");
        assertThat(ack.hasOrigClOrdID()).isFalse();

        ExecutionReportDecoder confirmation = decode(Objects.requireNonNull(
                builder.build(event(ExecType.REPLACE.wireValue(), 0, 0, 100, 63), ctx, 0)));
        assertThat(confirmation.execType()).isEqualTo('5');
        assertThat(confirmation.clOrdIDAsString()).isEqualTo("RPL-1");
        assertThat(confirmation.origClOrdIDAsString()).isEqualTo("ORD-001");
    }

    @Test
    @DisplayName("the dialect view of an acknowledgement with a cancel pending carries the order's own ClOrdID")
    void dialectViewOfAnAcknowledgementWithACancelPendingCarriesTheOrdersOwnClOrdId() {
        MutableOrderContext ctx = withPendingRequest(makeCtx(), false, "CXL-1");
        MutableOeExecReportView view = new MutableOeExecReportView();

        assertThat(builder.fill(event(ExecType.NEW.wireValue(), 0, 0, 100, 64), ctx, 0, view)).isTrue();
        assertThat(view.clOrdId().toString()).isEqualTo("ORD-001");
        assertThat(view.hasOrigClOrdId()).isFalse();

        assertThat(builder.fill(event(ExecType.CANCELLED.wireValue(), 0, 0, 0, 65), ctx, 0, view)).isTrue();
        assertThat(view.clOrdId().toString()).isEqualTo("CXL-1");
        assertThat(view.origClOrdId().toString()).isEqualTo("ORD-001");
    }

    @Test
    @DisplayName("the live route resolves a request and names it; a spare following its active leaves it")
    void theLiveRouteResolvesARequestAndASpareFollowingLeavesIt() {
        MutableOrderContext spare = withPendingRequest(makeCtx(), false, "CXL-1");
        MutableOeExecReportView view = new MutableOeExecReportView();

        assertThat(builder.fill(event(ExecType.CANCELLED.wireValue(), 0, 0, 0, 70), spare, 0, view, false)).isTrue();
        assertThat(spare.pendingRequest()).as("the active's journal ends it").isNotNull();
        assertThat(builder.resolvedRequest()).isNull();

        MutableOrderContext active = withPendingRequest(makeCtx(), false, "CXL-1");
        assertThat(builder.fill(event(ExecType.CANCELLED.wireValue(), 0, 0, 0, 71), active, 0, view, true)).isTrue();
        assertThat(active.pendingRequest()).isNull();
        assertThat(builder.resolvedRequest()).isEqualTo("CXL-1");

        builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 72), makeCtx(), 0);
        assertThat(builder.resolvedRequest()).as("reset for each event").isNull();
    }

    @Test
    @DisplayName("an acknowledgement with no request pending carries the order's current ClOrdID")
    void acknowledgementWithNoRequestPendingCarriesTheCurrentClOrdId() {
        MutableOrderContext ctx = makeCtx();
        ctx.updateClOrdId("ORD-002");

        ExecutionReportDecoder ack = decode(Objects.requireNonNull(
                builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 66), ctx, 0)));
        assertThat(ack.clOrdIDAsString()).isEqualTo("ORD-002");
    }

    // --- T-0387: fills and status answers while a cancel or replace is pending ---

    @Test
    @DisplayName("a fill with a cancel pending carries the order's last accepted ClOrdID, the cancel's confirmation "
            + "the cancel's")
    void fillWithACancelPendingCarriesTheLastAcceptedClOrdId() {
        MutableOrderContext ctx = makeCtx();
        builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 80), ctx, 0);
        withPendingRequest(ctx, false, "CXL-1");

        ExecutionReportDecoder fill = decode(Objects.requireNonNull(
                builder.build(event(ExecType.PARTIAL_FILL.wireValue(), PX_1, 40, 60, 81), ctx, 0)));
        assertThat(fill.execType()).isEqualTo('F');
        assertThat(fill.clOrdIDAsString()).isEqualTo("ORD-001");
        assertThat(fill.hasOrigClOrdID()).isFalse();
        assertThat(ctx.pendingRequest()).as("a fill leaves the request pending").isNotNull();

        ExecutionReportDecoder confirmation = decode(Objects.requireNonNull(
                builder.build(event(ExecType.CANCELLED.wireValue(), 0, 0, 0, 82), ctx, 0)));
        assertThat(confirmation.clOrdIDAsString()).isEqualTo("CXL-1");
        assertThat(confirmation.origClOrdIDAsString()).isEqualTo("ORD-001");
    }

    @Test
    @DisplayName("a full fill made before a pending replace carries the order's last accepted ClOrdID")
    void fullFillWithAReplacePendingCarriesTheLastAcceptedClOrdId() {
        MutableOrderContext ctx = withPendingRequest(makeCtx(), true, "RPL-1");

        ExecutionReportDecoder fill = decode(Objects.requireNonNull(
                builder.build(event(ExecType.FILL.wireValue(), PX_1, 100, 0, 83), ctx, 0)));
        assertThat(fill.ordStatus()).isEqualTo('2');
        assertThat(fill.clOrdIDAsString()).isEqualTo("ORD-001");
        assertThat(fill.hasOrigClOrdID()).isFalse();
    }

    @Test
    @DisplayName("the dialect view of a fill with a cancel pending carries the order's last accepted ClOrdID")
    void dialectViewOfAFillWithACancelPendingCarriesTheLastAcceptedClOrdId() {
        MutableOrderContext ctx = withPendingRequest(makeCtx(), false, "CXL-1");
        MutableOeExecReportView view = new MutableOeExecReportView();

        assertThat(builder.fill(event(ExecType.PARTIAL_FILL.wireValue(), PX_1, 40, 60, 84), ctx, 0, view)).isTrue();
        assertThat(view.clOrdId().toString()).isEqualTo("ORD-001");
        assertThat(view.hasOrigClOrdId()).isFalse();
    }

    @Test
    @DisplayName("an expiry with a replace pending carries the order's last accepted ClOrdID and no OrigClOrdID")
    void expiryWithAReplacePendingCarriesTheLastAcceptedClOrdId() {
        MutableOrderContext ctx = withPendingRequest(makeCtx(), true, "RPL-1");

        ExecutionReportDecoder expiry = decode(Objects.requireNonNull(
                builder.build(event(ExecType.EXPIRED.wireValue(), 0, 0, 0, 85), ctx, 0)));
        assertThat(expiry.execType()).isEqualTo('C');
        assertThat(expiry.clOrdIDAsString()).isEqualTo("ORD-001");
        assertThat(expiry.hasOrigClOrdID()).isFalse();
    }

    @Test
    @DisplayName("a replace's own fill, marked by matching, carries the replace's ClOrdID before its confirmation")
    void replacesOwnFillCarriesTheReplacesClOrdId() {
        MutableOrderContext ctx = withPendingRequest(makeCtx(), true, "RPL-1");

        ExecutionReportDecoder fill = decode(Objects.requireNonNull(
                builder.build(event(ExecType.FILL.wireValue(), PX_1, 100, 0, 87, true), ctx, 0)));
        assertThat(fill.clOrdIDAsString()).isEqualTo("RPL-1");
        assertThat(fill.hasOrigClOrdID()).isFalse();

        ExecutionReportDecoder confirmation = decode(Objects.requireNonNull(
                builder.build(event(ExecType.REPLACE.wireValue(), 0, 0, 0, 88), ctx, 0)));
        assertThat(confirmation.clOrdIDAsString()).isEqualTo("RPL-1");
        assertThat(confirmation.origClOrdIDAsString()).isEqualTo("ORD-001");
    }

    @Test
    @DisplayName("a marked fill with a cancel pending carries the order's last accepted ClOrdID")
    void markedFillWithACancelPendingCarriesTheLastAcceptedClOrdId() {
        MutableOrderContext ctx = withPendingRequest(makeCtx(), false, "CXL-1");

        ExecutionReportDecoder fill = decode(Objects.requireNonNull(
                builder.build(event(ExecType.PARTIAL_FILL.wireValue(), PX_1, 40, 60, 90, true), ctx, 0)));
        assertThat(fill.clOrdIDAsString()).isEqualTo("ORD-001");
    }

    @Test
    @DisplayName("an unsolicited cancel with a replace pending carries the order's last accepted ClOrdID and no "
            + "OrigClOrdID")
    void unsolicitedCancelWithAReplacePendingCarriesTheLastAcceptedClOrdId() {
        MutableOrderContext ctx = withPendingRequest(makeCtx(), true, "RPL-1");

        ExecutionReportDecoder cancel = decode(Objects.requireNonNull(
                builder.build(event(ExecType.CANCELLED.wireValue(), 0, 0, 0, 89), ctx, 0)));
        assertThat(cancel.execType()).isEqualTo('4');
        assertThat(cancel.clOrdIDAsString()).isEqualTo("ORD-001");
        assertThat(cancel.hasOrigClOrdID()).isFalse();
    }

    @Test
    @DisplayName("a spare's replace confirmation, which leaves the request, carries the replace's ClOrdID")
    void sparesReplaceConfirmationCarriesTheRequestsClOrdId() {
        MutableOrderContext ctx = withPendingRequest(makeCtx(), true, "RPL-1");
        MutableOeExecReportView view = new MutableOeExecReportView();

        assertThat(builder.fill(event(ExecType.REPLACE.wireValue(), 0, 0, 100, 86), ctx, 0, view, false)).isTrue();
        assertThat(ctx.pendingRequest()).isNotNull();
        assertThat(view.clOrdId().toString()).isEqualTo("RPL-1");
        assertThat(view.origClOrdId().toString()).isEqualTo("ORD-001");
    }

    @Test
    @DisplayName("an order-status answer with a request pending carries the order's last accepted ClOrdID")
    void orderStatusWithARequestPendingCarriesTheLastAcceptedClOrdId() {
        MutableOrderContext ctx = withPendingRequest(makeCtx(), true, "RPL-1");
        ExecutionReportDecoder status = decode(builder.buildOrderStatus(ctx, "MS-REQ-9"));
        assertThat(status.execType()).isEqualTo('I');
        assertThat(status.clOrdIDAsString()).isEqualTo("ORD-001");

        MutableOeExecReportView view = new MutableOeExecReportView();
        builder.fillOrderStatus(ctx, "MS-REQ-10", view);
        assertThat(view.clOrdId().toString()).isEqualTo("ORD-001");

        ctx.clearPendingRequest();
        builder.fillOrderStatus(ctx, "MS-REQ-11", view);
        assertThat(view.clOrdId().toString()).as("once the request is confirmed").isEqualTo("RPL-1");
    }

    // --- ExpireDate (tag 432) for GTD orders ---

    @Test
    @DisplayName("should emit expire date when gtd order with expire date")
    void shouldEmitExpireDateWhenGtdOrderWithExpireDate() {
        OrderContext immutable = new OrderContext(
                (1L << 48) | 1L, "ORD-GTD", 1, 1, 0, 0, 6,
                PX_1, 100L, 0L, 0L, 0, 0, System.currentTimeMillis() + 86_400_000L, 0L,
                "20261231", 0L, (byte) 0, 0, 0L, 0);
        MutableOrderContext ctx = new MutableOrderContext(immutable, "AAPL", null);
        ExecutionReportEncoder encoder = Objects.requireNonNull(
                builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 39), ctx, 0));
        ExecutionReportDecoder decoder = decode(encoder);
        assertThat(decoder.hasExpireDate()).isTrue();
        assertThat(decoder.expireDateAsString()).isEqualTo("20261231");
    }

    @Test
    @DisplayName("should omit expire date when non gtd order")
    void shouldOmitExpireDateWhenNonGtdOrder() {
        ExecutionReportEncoder encoder = Objects.requireNonNull(
                builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 40), makeCtx(), 0));
        assertThat(decode(encoder).hasExpireDate()).isFalse();
    }

    // --- StopPx (tag 99) for stop orders ---

    @Test
    @DisplayName("should emit stop px when stop order")
    void shouldEmitStopPxWhenStopOrder() {
        OrderContext immutable = new OrderContext(
                (1L << 48) | 1L, "ORD-STOP", 1, 1, 0, 4, 0,
                PX_1, 100L, 0L, 0L, 0, 0, 0L, 0L, null, PX_9_5, (byte) 0, 0, 0L, 0);
        MutableOrderContext ctx = new MutableOrderContext(immutable, "AAPL", null);
        ExecutionReportEncoder encoder = Objects.requireNonNull(
                builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 41), ctx, 0));
        ExecutionReportDecoder decoder = decode(encoder);
        assertThat(decoder.hasStopPx()).isTrue();
        assertThat(decoder.stopPx().toDouble()).isCloseTo(9.5, Offset.offset(0.0001));
    }

    @Test
    @DisplayName("should omit stop px when non stop order")
    void shouldOmitStopPxWhenNonStopOrder() {
        ExecutionReportEncoder encoder = Objects.requireNonNull(
                builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 42), makeCtx(), 0));
        assertThat(decode(encoder).hasStopPx()).isFalse();
    }

    // --- buildOrderStatus (35=AF response stream) ---

    @Test
    @DisplayName("build order status sets exec type i and ord status new for unfilled order")
    void buildOrderStatusSetsExecTypeIAndOrdStatusNewForUnfilledOrder() {
        ExecutionReportDecoder decoder = decode(builder.buildOrderStatus(makeCtx(), "MS-REQ-1"));
        assertThat(decoder.header().msgTypeAsString()).isEqualTo("8");
        assertThat(decoder.execType()).isEqualTo('I');
        assertThat(decoder.ordStatus()).isEqualTo('0');
        assertThat(decoder.clOrdIDAsString()).isEqualTo("ORD-001");
        assertThat(decoder.symbolAsString()).isEqualTo("AAPL");
        assertThat(decoder.massStatusReqIDAsString()).isEqualTo("MS-REQ-1");
        assertThat(decoder.orderQty().toDouble()).isEqualTo(100.0);
        assertThat(decoder.leavesQty().toDouble()).isEqualTo(100.0);
        assertThat(decoder.cumQty().toDouble()).isEqualTo(0.0);
    }

    @Test
    @DisplayName("build order status sets ord status partial fill when cum qty positive and leaves positive")
    void buildOrderStatusSetsOrdStatusPartialFillWhenCumQtyPositiveAndLeavesPositive() {
        MutableOrderContext ctx = makeCtx();
        ctx.addFill(40L, PX_1);
        ExecutionReportDecoder decoder = decode(builder.buildOrderStatus(ctx, "MS-REQ-2"));
        assertThat(decoder.ordStatus()).isEqualTo('1');
        assertThat(decoder.cumQty().toDouble()).isEqualTo(40.0);
        assertThat(decoder.leavesQty().toDouble()).isEqualTo(60.0);
    }

    @Test
    @DisplayName("build order status does not set last px or last qty")
    void buildOrderStatusDoesNotSetLastPxOrLastQty() {
        ExecutionReportDecoder decoder = decode(builder.buildOrderStatus(makeCtx(), "MS-REQ-3"));
        assertThat(decoder.hasLastPx()).isFalse();
        assertThat(decoder.hasLastQty()).isFalse();
    }

    @Test
    @DisplayName("build order status does not mutate context nor fire duplicate filter")
    void buildOrderStatusDoesNotMutateContextNorFireDuplicateFilter() {
        MutableOrderContext ctx = makeCtx();
        long cumQtyBefore = ctx.cumQty();
        long leavesBefore = ctx.leavesQty();
        builder.buildOrderStatus(ctx, "MS-REQ-A");
        builder.buildOrderStatus(ctx, "MS-REQ-B");
        assertThat(ctx.cumQty()).isEqualTo(cumQtyBefore);
        assertThat(ctx.leavesQty()).isEqualTo(leavesBefore);
    }

    @Test
    @DisplayName("build order status echoes mass status req id")
    void buildOrderStatusEchoesMassStatusReqId() {
        ExecutionReportDecoder decoder = decode(builder.buildOrderStatus(makeCtx(), "MY-CORRELATION-XYZ"));
        assertThat(decoder.massStatusReqIDAsString()).isEqualTo("MY-CORRELATION-XYZ");
    }

    // --- T-0045: suspend builders ---

    @Test
    @DisplayName("build suspended emits exec type 9 and ord status 9")
    void buildSuspendedEmitsExecType9AndOrdStatus9() {
        MutableOrderContext ctx = makeCtx();
        ctx.markSuspended();

        ExecutionReportDecoder decoder = decode(builder.buildSuspended(ctx));

        assertThat(decoder.execType()).isEqualTo('9');
        assertThat(decoder.ordStatus()).isEqualTo('9');
        assertThat(decoder.clOrdIDAsString()).isEqualTo("ORD-001");
        assertThat(decoder.leavesQty().toDouble()).isEqualTo(100.0);
        assertThat(decoder.cumQty().toDouble()).isEqualTo(0.0);
        // No MassStatusReqID — suspended ERs flow on the participant
        // session stream, not in response to a 35=AF.
        assertThat(decoder.hasMassStatusReqID()).isFalse();
    }

    @Test
    @DisplayName("build suspended cancel emits exec type 4 and ord status 4 leaves zero")
    void buildSuspendedCancelEmitsExecType4AndOrdStatus4LeavesZero() {
        MutableOrderContext ctx = makeCtx();
        ctx.markSuspended();

        ExecutionReportDecoder decoder = decode(builder.buildSuspendedCancel(ctx));

        assertThat(decoder.execType()).isEqualTo('4');
        assertThat(decoder.ordStatus()).isEqualTo('4');
        assertThat(decoder.leavesQty().toDouble()).isEqualTo(0.0);
        assertThat(decoder.cumQty().toDouble()).isEqualTo(0.0);
    }

    @Test
    @DisplayName("build order status suspended context emits ord status 9")
    void buildOrderStatusSuspendedContextEmitsOrdStatus9() {
        MutableOrderContext ctx = makeCtx();
        ctx.markSuspended();

        ExecutionReportDecoder decoder = decode(builder.buildOrderStatus(ctx, "MS-REQ-SUSP"));

        assertThat(decoder.execType()).isEqualTo('I');
        assertThat(decoder.ordStatus()).isEqualTo('9');
    }

    // --- T-0134: FIX Side (tag 54) wire-value regression ---
    //
    // 0-based domainSide → 1-based FIX wire form ('1'=Buy, '2'=Sell).

    private MutableOrderContext makeCtxWithSide(final int domainSide) {
        OrderContext immutable = new OrderContext(
                (1L << 48) | 1L, "ORD-001", 1, 1, domainSide, 0, 0,
                PX_1, 100L, 0L, 0L, 0, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        return new MutableOrderContext(immutable, "AAPL", "ACC1");
    }

    @Test
    @DisplayName("build emits fix 54 buy for domain side 0")
    void buildEmitsFix54BuyForDomainSide0() {
        ExecutionReportEncoder encoder = Objects.requireNonNull(
                builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 100), makeCtxWithSide(0), 0));
        assertThat(decode(encoder).side()).isEqualTo('1');
    }

    @Test
    @DisplayName("build emits fix 54 sell for domain side 1")
    void buildEmitsFix54SellForDomainSide1() {
        ExecutionReportEncoder encoder = Objects.requireNonNull(
                builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 101), makeCtxWithSide(1), 0));
        assertThat(decode(encoder).side()).isEqualTo('2');
    }

    @Test
    @DisplayName("build order status emits fix 54 buy for domain side 0")
    void buildOrderStatusEmitsFix54BuyForDomainSide0() {
        ExecutionReportEncoder encoder = builder.buildOrderStatus(makeCtxWithSide(0), "MS-REQ-SIDE-BUY");
        assertThat(decode(encoder).side()).isEqualTo('1');
    }

    @Test
    @DisplayName("build order status emits fix 54 sell for domain side 1")
    void buildOrderStatusEmitsFix54SellForDomainSide1() {
        ExecutionReportEncoder encoder = builder.buildOrderStatus(makeCtxWithSide(1), "MS-REQ-SIDE-SELL");
        assertThat(decode(encoder).side()).isEqualTo('2');
    }

    @Test
    @DisplayName("build suspended emits fix 54 buy for domain side 0")
    void buildSuspendedEmitsFix54BuyForDomainSide0() {
        MutableOrderContext ctx = makeCtxWithSide(0);
        ctx.markSuspended();
        assertThat(decode(builder.buildSuspended(ctx)).side()).isEqualTo('1');
    }

    @Test
    @DisplayName("build suspended emits fix 54 sell for domain side 1")
    void buildSuspendedEmitsFix54SellForDomainSide1() {
        MutableOrderContext ctx = makeCtxWithSide(1);
        ctx.markSuspended();
        assertThat(decode(builder.buildSuspended(ctx)).side()).isEqualTo('2');
    }
}
