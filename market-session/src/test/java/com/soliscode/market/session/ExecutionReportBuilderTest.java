package com.soliscode.market.session;

import java.util.Objects;

import org.assertj.core.data.Offset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.InMemoryInstrumentService;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TradingMode;

import quickfix.Message;
import quickfix.field.Account;
import quickfix.field.AvgPx;
import quickfix.field.ClOrdID;
import quickfix.field.CumQty;
import quickfix.field.ExpireDate;
import quickfix.field.HandlInst;
import quickfix.field.LastPx;
import quickfix.field.LastQty;
import quickfix.field.LeavesQty;
import quickfix.field.MsgType;
import quickfix.field.OrdStatus;
import quickfix.field.OrdType;
import quickfix.field.OrderID;
import quickfix.field.OrderQty;
import quickfix.field.OrigClOrdID;
import quickfix.field.Price;
import quickfix.field.StopPx;
import quickfix.field.Symbol;
import quickfix.field.TimeInForce;
import quickfix.field.TransactTime;

import static org.assertj.core.api.Assertions.assertThat;

/// ExecutionReportBuilder: SBE-to-FIX ExecType mapping, OrdStatus derivation,
/// fill tracking, AvgPx computation, duplicate filter, pendingReplace clearing.
@Tag("unit")
class ExecutionReportBuilderTest {

    private ExecutionReportBuilder builder;
    private DuplicateEventFilter filter;
    private LastTradePriceCache lastTradePriceCache;

    @BeforeEach
    void setUp() {
        filter = new DuplicateEventFilter(2);
        InMemoryInstrumentService instrumentService = new InMemoryInstrumentService();
        instrumentService.applyInstrumentCreated(
                new Instrument(1, "AAPL", 100, 0, 0, 1, 0, TradingMode.ORDER,
                        0, 0, false, null, 0, 0, false, false, "DEFAULT", 0, 0),
                Principal.SYSTEM);
        lastTradePriceCache = new LastTradePriceCache(16);
        builder = new ExecutionReportBuilder(
                new ExecIdGenerator(0), filter, instrumentService, lastTradePriceCache);
    }

    private MatchingEvent event(final int execType, final long fillPx, final long fillQty, final long leavesQty,
                                final long seqNo) {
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
        };
    }

    private MutableOrderContext makeCtx() {
        OrderContext immutable = new OrderContext(
                (1L << 48) | 1L, "ORD-001", 1, 1, 0, 0, 0,
                10000L, 100L, 0L, 0L, 0, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        return new MutableOrderContext(immutable, "AAPL", "ACC1");
    }

    // --- ExecType mapping ---

    @Test
    void should_mapSbeNew_to_fixExecType0() throws Exception {
        Message msg = Objects.requireNonNull(
                builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 1), makeCtx(), 0));
        assertThat(msg).isNotNull();
        assertThat(msg.getChar(quickfix.field.ExecType.FIELD)).isEqualTo('0');
    }

    @Test
    void should_mapSbePartialFill_to_fixExecTypeF() throws Exception {
        Message msg = Objects.requireNonNull(
                builder.build(event(ExecType.PARTIAL_FILL.wireValue(), 10000, 50, 50, 2), makeCtx(), 0));
        assertThat(msg.getChar(quickfix.field.ExecType.FIELD)).isEqualTo('F');
    }

    @Test
    void should_mapSbeFill_to_fixExecTypeF() throws Exception {
        Message msg = Objects.requireNonNull(
                builder.build(event(ExecType.FILL.wireValue(), 10000, 100, 0, 3), makeCtx(), 0));
        assertThat(msg.getChar(quickfix.field.ExecType.FIELD)).isEqualTo('F');
    }

    @Test
    void should_mapSbeCancelled_to_fixExecType4() throws Exception {
        Message msg = Objects.requireNonNull(
                builder.build(event(ExecType.CANCELLED.wireValue(), 0, 0, 0, 4), makeCtx(), 0));
        assertThat(msg.getChar(quickfix.field.ExecType.FIELD)).isEqualTo('4');
    }

    @Test
    void should_mapSbeRejected_to_fixExecType8() throws Exception {
        Message msg = Objects.requireNonNull(
                builder.build(event(ExecType.REJECTED.wireValue(), 0, 0, 0, 5), makeCtx(), 0));
        assertThat(msg.getChar(quickfix.field.ExecType.FIELD)).isEqualTo('8');
    }

    @Test
    void should_mapSbeReplace_to_fixExecType5() throws Exception {
        Message msg = Objects.requireNonNull(
                builder.build(event(ExecType.REPLACE.wireValue(), 0, 0, 50, 6), makeCtx(), 0));
        assertThat(msg.getChar(quickfix.field.ExecType.FIELD)).isEqualTo('5');
    }

    @Test
    void should_mapSbeExpired_to_fixExecTypeC() throws Exception {
        Message msg = Objects.requireNonNull(
                builder.build(event(ExecType.EXPIRED.wireValue(), 0, 0, 0, 7), makeCtx(), 0));
        assertThat(msg.getChar(quickfix.field.ExecType.FIELD)).isEqualTo('C');
    }

    @Test
    void should_emitHandlInst_asChar1() throws Exception {
        Message msg = Objects.requireNonNull(
                builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 26), makeCtx(), 0));
        assertThat(msg.getChar(HandlInst.FIELD)).isEqualTo('1');
    }

    // --- OrdStatus derivation ---

    @Test
    void should_deriveOrdStatusFilled_when_leavesQtyZero_and_fill() throws Exception {
        Message msg = Objects.requireNonNull(
                builder.build(event(ExecType.FILL.wireValue(), 10000, 100, 0, 8), makeCtx(), 0));
        assertThat(msg.getChar(OrdStatus.FIELD)).isEqualTo('2');
    }

    @Test
    void should_deriveOrdStatusPartiallyFilled_when_leavesQtyPositive() throws Exception {
        Message msg = Objects.requireNonNull(
                builder.build(event(ExecType.PARTIAL_FILL.wireValue(), 10000, 50, 50, 9), makeCtx(), 0));
        assertThat(msg.getChar(OrdStatus.FIELD)).isEqualTo('1');
    }

    // --- Fill tracking ---

    @Test
    void should_updateCumQty_when_fillReceived() {
        MutableOrderContext ctx = makeCtx();
        builder.build(event(ExecType.PARTIAL_FILL.wireValue(), 10000, 50, 50, 10), ctx, 0);
        assertThat(ctx.cumQty()).isEqualTo(50);
    }

    @Test
    void should_updateCumNotional_when_fillReceived() {
        MutableOrderContext ctx = makeCtx();
        builder.build(event(ExecType.PARTIAL_FILL.wireValue(), 10000, 10, 90, 11), ctx, 0);
        assertThat(ctx.cumNotional()).isEqualTo(10L * 10000L);
    }

    @Test
    void should_computeAvgPx_from_cumNotional_and_cumQty() throws Exception {
        MutableOrderContext ctx = makeCtx();
        builder.build(event(ExecType.PARTIAL_FILL.wireValue(), 10000, 50, 50, 12), ctx, 0);
        Message msg = Objects.requireNonNull(
                builder.build(event(ExecType.FILL.wireValue(), 20000, 50, 0, 13), ctx, 0));
        double avgPx = msg.getDouble(AvgPx.FIELD);
        assertThat(avgPx).isCloseTo(1.5, Offset.offset(0.001));
    }

    @Test
    void should_setAvgPxZero_when_noFill() throws Exception {
        MutableOrderContext ctx = makeCtx();
        Message msg = Objects.requireNonNull(
                builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 14), ctx, 0));
        assertThat(msg.getDouble(AvgPx.FIELD)).isEqualTo(0.0);
    }

    // --- Fill price tags ---

    @Test
    void should_setLastPxAndLastQty_when_fillEvent() {
        Message msg = Objects.requireNonNull(
                builder.build(event(ExecType.FILL.wireValue(), 15000, 100, 0, 15), makeCtx(), 0));
        assertThat(msg.isSetField(LastPx.FIELD)).isTrue();
        assertThat(msg.isSetField(LastQty.FIELD)).isTrue();
    }

    // --- ClOrdId and OrderId population ---

    @Test
    void should_populateClOrdIdFromOrderContext() throws Exception {
        Message msg = Objects.requireNonNull(
                builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 16), makeCtx(), 0));
        assertThat(msg.getString(ClOrdID.FIELD)).isEqualTo("ORD-001");
    }

    @Test
    void should_populateOrderIdAsDecimalString() throws Exception {
        long orderId = (1L << 48) | 1L;
        Message msg = Objects.requireNonNull(
                builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 17), makeCtx(), 0));
        assertThat(msg.getString(OrderID.FIELD)).isEqualTo(Long.toString(orderId));
    }

    // --- PendingReplace clearing ---

    @Test
    void should_clearPendingReplaceFlag_when_resolutionEvent() {
        MutableOrderContext ctx = makeCtx();
        ctx.setPendingReplace(true);
        builder.build(event(ExecType.CANCELLED.wireValue(), 0, 0, 0, 18), ctx, 0);
        assertThat(ctx.isPendingReplace()).isFalse();
    }

    @Test
    void should_notClearPendingReplace_when_partialFill() {
        MutableOrderContext ctx = makeCtx();
        ctx.setPendingReplace(true);
        builder.build(event(ExecType.PARTIAL_FILL.wireValue(), 10000, 50, 50, 19), ctx, 0);
        assertThat(ctx.isPendingReplace()).isTrue();
    }

    // --- Duplicate event filter ---

    @Test
    void should_returnNull_when_duplicateEventFilterRejects() {
        MutableOrderContext ctx = makeCtx();
        builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 20), ctx, 0);
        Message dup = builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 20), ctx, 0);
        assertThat(dup).isNull();
    }

    // --- Last trade price cache feed ---

    @Test
    void should_feedLastTradePrice_when_fillOccurs() {
        builder.build(event(ExecType.FILL.wireValue(), 15000, 100, 0, 21), makeCtx(), 0);
        assertThat(lastTradePriceCache.getLastPrice(1)).isEqualTo(15000L);
    }

    // --- OTR monitor ---

    @Test
    void should_recordTrade_on_otrMonitor_when_fill() {
        OrderToTradeMonitor otr = new OrderToTradeMonitor(300);
        builder.setSessionRateLimitCtx(new SessionRateLimitContext(null, otr));
        builder.build(event(ExecType.FILL.wireValue(), 10000, 100, 0, 22), makeCtx(), 0);
        assertThat(otr.currentRatio()).isLessThan(Double.POSITIVE_INFINITY);
    }

    @Test
    void should_notRecordTrade_when_newEvent() {
        OrderToTradeMonitor otr = new OrderToTradeMonitor(300);
        builder.setSessionRateLimitCtx(new SessionRateLimitContext(null, otr));
        builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 23), makeCtx(), 0);
        assertThat(otr.currentRatio()).isEqualTo(0.0);
    }

    // --- Account tag ---

    @Test
    void should_includeAccountTag_when_accountPresent() throws Exception {
        Message msg = Objects.requireNonNull(
                builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 24), makeCtx(), 0));
        assertThat(msg.getString(Account.FIELD)).isEqualTo("ACC1");
    }

    @Test
    void should_omitAccountTag_when_accountAbsent() {
        OrderContext immutable = new OrderContext(
                (1L << 48) | 1L, "ORD-001", 1, 1, 0, 0, 0,
                10000L, 100L, 0L, 0L, 0, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        MutableOrderContext ctx = new MutableOrderContext(immutable, "AAPL", null);
        Message msg = Objects.requireNonNull(
                builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 25), ctx, 0));
        assertThat(msg.isSetField(Account.FIELD)).isFalse();
    }

    // --- Item 1.6: OrdType, OrderQty, Price, TimeInForce, TransactTime ---

    @Test
    void should_emitOrdType_limitOrder_asChar2() throws Exception {
        Message msg = Objects.requireNonNull(
                builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 30), makeCtx(), 0));
        assertThat(msg.getChar(OrdType.FIELD)).isEqualTo('2');
    }

    @Test
    void should_emitOrdType_marketOrder_asChar1() throws Exception {
        OrderContext immutable = new OrderContext(
                (1L << 48) | 1L, "ORD-MKT", 1, 1, 0, /*orderType=Market*/1, 0,
                0L, 100L, 0L, 0L, 0, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        MutableOrderContext ctx = new MutableOrderContext(immutable, "AAPL", null);
        Message msg = Objects.requireNonNull(
                builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 31), ctx, 0));
        assertThat(msg.getChar(OrdType.FIELD)).isEqualTo('1');
    }

    @Test
    void should_emitOrderQty() throws Exception {
        Message msg = Objects.requireNonNull(
                builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 32), makeCtx(), 0));
        assertThat(msg.getDouble(OrderQty.FIELD)).isEqualTo(100.0);
    }

    @Test
    void should_emitPrice_when_limitOrder() throws Exception {
        Message msg = Objects.requireNonNull(
                builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 33), makeCtx(), 0));
        assertThat(msg.isSetField(Price.FIELD)).isTrue();
        assertThat(msg.getDouble(Price.FIELD))
                .isCloseTo(1.0, Offset.offset(0.0001));
    }

    @Test
    void should_omitPrice_when_marketOrder() throws Exception {
        OrderContext immutable = new OrderContext(
                (1L << 48) | 1L, "ORD-MKT2", 1, 1, 0, 1, 0,
                0L, 100L, 0L, 0L, 0, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        MutableOrderContext ctx = new MutableOrderContext(immutable, "AAPL", null);
        Message msg = Objects.requireNonNull(
                builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 34), ctx, 0));
        assertThat(msg.isSetField(Price.FIELD)).isFalse();
    }

    @Test
    void should_emitTimeInForce_fromOrderContext() throws Exception {
        // timeInForce=0 (DAY) in makeCtx() → FIX char '0'
        Message msg = Objects.requireNonNull(
                builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 35), makeCtx(), 0));
        assertThat(msg.getChar(TimeInForce.FIELD)).isEqualTo('0');
    }

    @Test
    void should_emitTransactTime() throws Exception {
        Message msg = Objects.requireNonNull(
                builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 36), makeCtx(), 0));
        assertThat(msg.isSetField(TransactTime.FIELD)).isTrue();
    }

    // --- Item 1.7: OrigClOrdID on Replace ---

    @Test
    void should_emitOrigClOrdId_on_replace() throws Exception {
        MutableOrderContext ctx = makeCtx();    // initial clOrdId = "ORD-001"
        ctx.updateClOrdId("ORD-002");           // saves "ORD-001" as prevClOrdId
        Message msg = Objects.requireNonNull(
                builder.build(event(ExecType.REPLACE.wireValue(), 0, 0, 100, 37), ctx, 0));
        assertThat(msg.getString(OrigClOrdID.FIELD)).isEqualTo("ORD-001");
        assertThat(msg.getString(ClOrdID.FIELD)).isEqualTo("ORD-002");
    }

    @Test
    void should_notEmitOrigClOrdId_on_new() throws Exception {
        Message msg = Objects.requireNonNull(
                builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 38), makeCtx(), 0));
        assertThat(msg.isSetField(OrigClOrdID.FIELD)).isFalse();
    }

    // --- Item 1.9: ExpireDate (tag 432) for GTD orders ---

    @Test
    void should_emitExpireDate_when_gtdOrderWithExpireDate() throws Exception {
        OrderContext immutable = new OrderContext(
                (1L << 48) | 1L, "ORD-GTD", 1, 1, 0, 0, 6,
                10000L, 100L, 0L, 0L, 0, 0, System.currentTimeMillis() + 86_400_000L, 0L,
                "20261231", 0L, (byte) 0, 0, 0L, 0);
        MutableOrderContext ctx = new MutableOrderContext(immutable, "AAPL", null);
        Message msg = Objects.requireNonNull(
                builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 39), ctx, 0));
        assertThat(msg.isSetField(ExpireDate.FIELD)).isTrue();
        assertThat(msg.getString(ExpireDate.FIELD)).isEqualTo("20261231");
    }

    @Test
    void should_omitExpireDate_when_nonGtdOrder() throws Exception {
        Message msg = Objects.requireNonNull(
                builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 40), makeCtx(), 0));
        assertThat(msg.isSetField(ExpireDate.FIELD)).isFalse();
    }

    // --- Item 1.10: StopPx (tag 99) for stop orders ---

    @Test
    void should_emitStopPx_when_stopOrder() throws Exception {
        OrderContext immutable = new OrderContext(
                (1L << 48) | 1L, "ORD-STOP", 1, 1, 0, 4, 0,
                10000L, 100L, 0L, 0L, 0, 0, 0L, 0L, null, 95000L, (byte) 0, 0, 0L, 0);
        MutableOrderContext ctx = new MutableOrderContext(immutable, "AAPL", null);
        Message msg = Objects.requireNonNull(
                builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 41), ctx, 0));
        assertThat(msg.isSetField(StopPx.FIELD)).isTrue();
        assertThat(msg.getDouble(StopPx.FIELD)).isCloseTo(9.5, Offset.offset(0.0001));
    }

    @Test
    void should_omitStopPx_when_nonStopOrder() throws Exception {
        Message msg = Objects.requireNonNull(
                builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 42), makeCtx(), 0));
        assertThat(msg.isSetField(StopPx.FIELD)).isFalse();
    }

    // --- buildOrderStatus (35=AF response stream) ---

    @Test
    void buildOrderStatus_setsExecTypeI_andOrdStatusNew_forUnfilledOrder() throws Exception {
        Message status = builder.buildOrderStatus(makeCtx(), "MS-REQ-1");
        assertThat(status.getHeader().getString(MsgType.FIELD)).isEqualTo("8");
        assertThat(status.getChar(quickfix.field.ExecType.FIELD)).isEqualTo('I');
        assertThat(status.getChar(OrdStatus.FIELD)).isEqualTo('0');
        assertThat(status.getString(ClOrdID.FIELD)).isEqualTo("ORD-001");
        assertThat(status.getString(Symbol.FIELD)).isEqualTo("AAPL");
        assertThat(status.getString(584)).isEqualTo("MS-REQ-1");
        assertThat(status.getDouble(OrderQty.FIELD)).isEqualTo(100.0);
        assertThat(status.getDouble(LeavesQty.FIELD)).isEqualTo(100.0);
        assertThat(status.getDouble(CumQty.FIELD)).isEqualTo(0.0);
    }

    @Test
    void buildOrderStatus_setsOrdStatusPartialFill_whenCumQtyPositiveAndLeavesPositive() throws Exception {
        MutableOrderContext ctx = makeCtx();
        // Simulate a partial fill on the side without going through MatchingEvent.
        ctx.addFill(40L, 10000L);
        Message status = builder.buildOrderStatus(ctx, "MS-REQ-2");
        assertThat(status.getChar(OrdStatus.FIELD)).isEqualTo('1');
        assertThat(status.getDouble(CumQty.FIELD)).isEqualTo(40.0);
        assertThat(status.getDouble(LeavesQty.FIELD)).isEqualTo(60.0);
    }

    @Test
    void buildOrderStatus_doesNotSetLastPxOrLastQty() throws Exception {
        Message status = builder.buildOrderStatus(makeCtx(), "MS-REQ-3");
        assertThat(status.isSetField(LastPx.FIELD)).isFalse();
        assertThat(status.isSetField(LastQty.FIELD)).isFalse();
    }

    @Test
    void buildOrderStatus_doesNotMutateContext_norFireDuplicateFilter() throws Exception {
        MutableOrderContext ctx = makeCtx();
        long cumQtyBefore = ctx.cumQty();
        long leavesBefore = ctx.leavesQty();
        // Build status twice — both should succeed (no duplicate-filter
        // engagement) and the context must be unchanged across calls.
        builder.buildOrderStatus(ctx, "MS-REQ-A");
        builder.buildOrderStatus(ctx, "MS-REQ-B");
        assertThat(ctx.cumQty()).isEqualTo(cumQtyBefore);
        assertThat(ctx.leavesQty()).isEqualTo(leavesBefore);
    }

    @Test
    void buildOrderStatus_echoesMassStatusReqId() throws Exception {
        Message status = builder.buildOrderStatus(makeCtx(), "MY-CORRELATION-XYZ");
        assertThat(status.getString(584)).isEqualTo("MY-CORRELATION-XYZ");
    }

    // --- T-0045: suspend builders ---

    /// `buildSuspended` emits `ExecType=9 (Suspended)` and
    /// `OrdStatus=9 (Suspended)` with `LeavesQty=quantity` and
    /// `CumQty=0` (a freshly suspended order has never traded).
    @Test
    void buildSuspended_emitsExecType9AndOrdStatus9() throws Exception {
        MutableOrderContext ctx = makeCtx();
        ctx.markSuspended();

        Message er = Objects.requireNonNull(builder.buildSuspended(ctx));

        assertThat(er.getChar(quickfix.field.ExecType.FIELD)).isEqualTo('9');
        assertThat(er.getChar(OrdStatus.FIELD)).isEqualTo('9');
        assertThat(er.getString(ClOrdID.FIELD)).isEqualTo("ORD-001");
        assertThat(er.getDouble(LeavesQty.FIELD)).isEqualTo(100.0);
        assertThat(er.getDouble(CumQty.FIELD)).isEqualTo(0.0);
        // No MassStatusReqID — suspended ERs flow on the participant
        // session stream, not in response to a 35=AF.
        assertThat(er.isSetField(584)).isFalse();
    }

    /// `buildSuspendedCancel` emits `ExecType=4 (Cancelled)` and
    /// `OrdStatus=4 (Cancelled)` with `LeavesQty=0` (the order is
    /// terminal).
    @Test
    void buildSuspendedCancel_emitsExecType4AndOrdStatus4_leavesZero() throws Exception {
        MutableOrderContext ctx = makeCtx();
        ctx.markSuspended();

        Message er = Objects.requireNonNull(builder.buildSuspendedCancel(ctx));

        assertThat(er.getChar(quickfix.field.ExecType.FIELD)).isEqualTo('4');
        assertThat(er.getChar(OrdStatus.FIELD)).isEqualTo('4');
        assertThat(er.getDouble(LeavesQty.FIELD)).isEqualTo(0.0);
        assertThat(er.getDouble(CumQty.FIELD)).isEqualTo(0.0);
    }

    /// `buildOrderStatus` overrides the derived OrdStatus to `9
    /// (Suspended)` when the context is marked suspended — this is the
    /// MassStatusRequest stream's view of a parked order.
    @Test
    void buildOrderStatus_suspendedContext_emitsOrdStatus9() throws Exception {
        MutableOrderContext ctx = makeCtx();
        ctx.markSuspended();

        Message status = builder.buildOrderStatus(ctx, "MS-REQ-SUSP");

        assertThat(status.getChar(quickfix.field.ExecType.FIELD)).isEqualTo('I');
        assertThat(status.getChar(OrdStatus.FIELD)).isEqualTo('9');
    }

    // --- T-0134: FIX Side (tag 54) wire-value regression ---
    //
    // The market's internal domainSide is 0-based (0=Buy, 1=Sell).
    // FIX 4.4 Side (tag 54) wire form is 1-based ('1'=Buy, '2'=Sell).
    // A previous off-by-one encoding emitted `54=0` for Buy (undefined
    // in FIX 4.4) and `54=1` for Sell (means Buy to a compliant
    // decoder) — silent data corruption on every outbound ER. These
    // tests assert the correct wire form at each of the three
    // `build*` entry points so a regression at any single call site
    // (build, buildOrderStatus, buildSuspendedReport) breaks the test.

    private MutableOrderContext makeCtxWithSide(final int domainSide) {
        OrderContext immutable = new OrderContext(
                (1L << 48) | 1L, "ORD-001", 1, 1, domainSide, 0, 0,
                10000L, 100L, 0L, 0L, 0, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        return new MutableOrderContext(immutable, "AAPL", "ACC1");
    }

    @Test
    void build_emitsFix54Buy_forDomainSide0() throws Exception {
        Message msg = Objects.requireNonNull(
                builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 100), makeCtxWithSide(0), 0));
        assertThat(msg.getChar(quickfix.field.Side.FIELD)).isEqualTo(quickfix.field.Side.BUY);
    }

    @Test
    void build_emitsFix54Sell_forDomainSide1() throws Exception {
        Message msg = Objects.requireNonNull(
                builder.build(event(ExecType.NEW.wireValue(), 0, 0, 100, 101), makeCtxWithSide(1), 0));
        assertThat(msg.getChar(quickfix.field.Side.FIELD)).isEqualTo(quickfix.field.Side.SELL);
    }

    @Test
    void buildOrderStatus_emitsFix54Buy_forDomainSide0() throws Exception {
        Message status = builder.buildOrderStatus(makeCtxWithSide(0), "MS-REQ-SIDE-BUY");
        assertThat(status.getChar(quickfix.field.Side.FIELD)).isEqualTo(quickfix.field.Side.BUY);
    }

    @Test
    void buildOrderStatus_emitsFix54Sell_forDomainSide1() throws Exception {
        Message status = builder.buildOrderStatus(makeCtxWithSide(1), "MS-REQ-SIDE-SELL");
        assertThat(status.getChar(quickfix.field.Side.FIELD)).isEqualTo(quickfix.field.Side.SELL);
    }

    @Test
    void buildSuspended_emitsFix54Buy_forDomainSide0() throws Exception {
        MutableOrderContext ctx = makeCtxWithSide(0);
        ctx.markSuspended();
        Message er = Objects.requireNonNull(builder.buildSuspended(ctx));
        assertThat(er.getChar(quickfix.field.Side.FIELD)).isEqualTo(quickfix.field.Side.BUY);
    }

    @Test
    void buildSuspended_emitsFix54Sell_forDomainSide1() throws Exception {
        MutableOrderContext ctx = makeCtxWithSide(1);
        ctx.markSuspended();
        Message er = Objects.requireNonNull(builder.buildSuspended(ctx));
        assertThat(er.getChar(quickfix.field.Side.FIELD)).isEqualTo(quickfix.field.Side.SELL);
    }
}
