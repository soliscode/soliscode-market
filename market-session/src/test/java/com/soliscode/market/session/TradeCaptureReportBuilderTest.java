package com.soliscode.market.session;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderContext;

import quickfix.Message;
import quickfix.field.LastPx;
import quickfix.field.LastQty;
import quickfix.field.MsgType;
import quickfix.field.NoSides;
import quickfix.field.OrderID;
import quickfix.field.Side;
import quickfix.field.TradeDate;
import quickfix.field.TradeReportID;
import quickfix.field.TradeReportTransType;
import quickfix.fix44.TradeCaptureReport;

import static org.assertj.core.api.Assertions.assertThat;

/// Phase 8.1 — verifies `TradeCaptureReportBuilder` produces a
/// FIX 4.4 `TradeCaptureReport` (MsgType=AE) carrying the
/// matching-side fields the spec requires:
///
///
///   - `TradeReportID` (tag 571), `TradeReportTransType`
///       (tag 487), `LastPx` (tag 31), `LastQty` (tag 32),
///       `TradeDate` (tag 75)
///   - Two `NoSides` (tag 552) entries — one for the aggressor
///       and one for the resting (passive) side, each carrying
///       `Side`, `OrderID`, `ClOrdID` from its
///       respective `MutableOrderContext`
///   - `TradeReportID` is unique per build call (monotonic)
@Tag("unit")
class TradeCaptureReportBuilderTest {

    private TradeCaptureReportBuilder builder;

    @BeforeEach
    void setUp() {
        builder = new TradeCaptureReportBuilder(new TradeReportIdGenerator(0L));
    }

    private MatchingEvent fillEvent(final long orderId, final long fillPx, final long fillQty, final long leavesQty) {
        return new MatchingEvent() {
            @Override public int eventType() { return 1; }
            @Override public long orderId() { return orderId; }
            // FILL
            @Override public int execType() { return 2; }
            @Override public long fillPrice() { return fillPx; }
            @Override public long fillQuantity() { return fillQty; }
            @Override public long leavesQuantity() { return leavesQty; }
            @Override public long cumulativeQuantity() { return fillQty; }
            @Override public long eventSeqNo() { return 1L; }
            @Override public long receiptTimestampNs() { return 0L; }
            @Override public long executionTimestampNs() { return 0L; }
            @Override public String clOrdId() { return ""; }
        };
    }

    private MutableOrderContext ctx(final long orderId, final String clOrdId, final int side, final int firmId) {
        OrderContext immutable = new OrderContext(
                orderId, clOrdId, /* instrumentId */ 1, /* sessionId */ 1,
                side, /* orderType */ 0, /* tif */ 0,
                10000L, 100L, 0L, 0L, /* accountId */ 0, firmId, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        return new MutableOrderContext(immutable, "AAPL", "ACC1");
    }

    @Test
    void should_buildTradeCaptureReportWithMsgTypeAE_andRequiredFields() throws Exception {
        MutableOrderContext aggressor = ctx(1001L, "AGG-1", /* BUY  */ 0, /* firm */ 1);
        MutableOrderContext resting   = ctx(2002L, "PAS-1", /* SELL */ 1, /* firm */ 2);
        aggressor.addFill(50L, 12_3450L);
        resting.addFill(50L, 12_3450L);

        MatchingEvent aggEvt = fillEvent(1001L, 12_3450L, 50L, 0L);
        MatchingEvent resEvt = fillEvent(2002L, 12_3450L, 50L, 0L);

        // 2023-11-14T22:13:20Z
        long ts = 1_700_000_000_000L;
        Message msg = builder.build(aggEvt, aggressor, resEvt, resting, ts, 0);

        assertThat(msg).isInstanceOf(TradeCaptureReport.class);
        assertThat(msg.getHeader().getString(MsgType.FIELD)).isEqualTo("AE");

        assertThat(msg.getString(TradeReportID.FIELD)).isNotBlank();
        assertThat(msg.getInt(TradeReportTransType.FIELD)).isEqualTo(0);
        assertThat(msg.getDouble(LastPx.FIELD)).isEqualTo(12.345);
        assertThat(msg.getDouble(LastQty.FIELD)).isEqualTo(50.0);
        assertThat(msg.getString(TradeDate.FIELD)).isEqualTo("20231114");
        assertThat(msg.getInt(NoSides.FIELD)).isEqualTo(2);
    }

    @Test
    void should_buildTwoNoSidesGroups_oneForAggressorAndOneForResting() throws Exception {
        MutableOrderContext aggressor = ctx(1001L, "AGG-1", /* BUY  */ 0, /* firm */ 1);
        MutableOrderContext resting   = ctx(2002L, "PAS-1", /* SELL */ 1, /* firm */ 2);
        aggressor.addFill(50L, 10_0000L);
        resting.addFill(50L, 10_0000L);

        Message msg = builder.build(
                fillEvent(1001L, 10_0000L, 50L, 0L), aggressor,
                fillEvent(2002L, 10_0000L, 50L, 0L), resting,
                System.currentTimeMillis(), 0);

        TradeCaptureReport.NoSides g1 = new TradeCaptureReport.NoSides();
        TradeCaptureReport.NoSides g2 = new TradeCaptureReport.NoSides();
        msg.getGroup(1, g1);
        msg.getGroup(2, g2);

        // Aggressor first, resting second.
        assertThat(g1.getChar(Side.FIELD)).isEqualTo('1');
        assertThat(g1.getString(OrderID.FIELD)).isEqualTo("1001");
        assertThat(g2.getChar(Side.FIELD)).isEqualTo('2');
        assertThat(g2.getString(OrderID.FIELD)).isEqualTo("2002");
    }

    @Test
    void should_assignMonotonicTradeReportIds_acrossSuccessiveBuilds() throws Exception {
        MutableOrderContext aggressor = ctx(1001L, "AGG-1", 0, 1);
        MutableOrderContext resting   = ctx(2002L, "PAS-1", 1, 2);
        aggressor.addFill(10L, 10_0000L);
        resting.addFill(10L, 10_0000L);

        Message m1 = builder.build(
                fillEvent(1001L, 10_0000L, 10L, 0L), aggressor,
                fillEvent(2002L, 10_0000L, 10L, 0L), resting, 1_700_000_000_000L, 0);
        Message m2 = builder.build(
                fillEvent(1001L, 10_0000L, 10L, 0L), aggressor,
                fillEvent(2002L, 10_0000L, 10L, 0L), resting, 1_700_000_000_000L, 0);

        long id1 = Long.parseLong(m1.getString(TradeReportID.FIELD));
        long id2 = Long.parseLong(m2.getString(TradeReportID.FIELD));
        assertThat(id2).isGreaterThan(id1);
    }

    // T-0134: per-side group emits FIX 4.4 Side wire value
    // ('1'=Buy, '2'=Sell) from 0-based domain side. Previously
    // emitted `54=0` for Buy (undefined) and `54=1` for Sell
    // (means Buy to a compliant decoder).
    @Test
    void should_emitFix54BuyAndSell_inNoSidesGroups_perDomainSide() throws Exception {
        MutableOrderContext aggressor = ctx(1001L, "AGG-1", /* BUY  */ 0, /* firm */ 1);
        MutableOrderContext resting   = ctx(2002L, "PAS-1", /* SELL */ 1, /* firm */ 2);
        aggressor.addFill(10L, 10_0000L);
        resting.addFill(10L, 10_0000L);

        Message msg = builder.build(
                fillEvent(1001L, 10_0000L, 10L, 0L), aggressor,
                fillEvent(2002L, 10_0000L, 10L, 0L), resting,
                1_700_000_000_000L, 0);

        TradeCaptureReport.NoSides g1 = new TradeCaptureReport.NoSides();
        TradeCaptureReport.NoSides g2 = new TradeCaptureReport.NoSides();
        msg.getGroup(1, g1);
        msg.getGroup(2, g2);

        assertThat(g1.getChar(Side.FIELD)).isEqualTo(Side.BUY);
        assertThat(g2.getChar(Side.FIELD)).isEqualTo(Side.SELL);
    }
}
