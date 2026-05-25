package com.soliscode.market.session;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.features.ExecInstFlags;

import quickfix.Message;
import quickfix.field.Account;
import quickfix.field.ClOrdID;
import quickfix.field.CumQty;
import quickfix.field.ExecInst;
import quickfix.field.LastPx;
import quickfix.field.LastQty;
import quickfix.field.LeavesQty;
import quickfix.field.NoSides;
import quickfix.field.OrdStatus;
import quickfix.field.OrderID;
import quickfix.field.Side;
import quickfix.field.TradeDate;
import quickfix.field.TradeReportID;
import quickfix.field.TradeReportTransType;
import quickfix.field.TransactTime;
import quickfix.fix44.TradeCaptureReport;

/// Builds FIX `TradeCaptureReport` (MsgType=AE) for drop copy sessions.
///
/// Constructs a report from two fill events and their `MutableOrderContext` objects
/// (aggressive side and passive side). The `NoSides` repeating group (tag 552) is populated
/// with buy-side and sell-side entries.
///
/// Thread safety: session thread (T1) only — no synchronization.
public final class TradeCaptureReportBuilder {

    @SuppressWarnings("UnusedVariable") // fixed-point scale, reachable once price conversion lands
    private static final long PRICE_SCALE = 10_000L;

    private final TradeReportIdGenerator tradeReportIdGenerator;

    /// Creates a builder backed by the given ID generator.
    ///
    /// @param tradeReportIdGeneratorArg the trade report ID source
    public TradeCaptureReportBuilder(final TradeReportIdGenerator tradeReportIdGeneratorArg) {
        this.tradeReportIdGenerator = tradeReportIdGeneratorArg;
    }

    /// Builds a `TradeCaptureReport` from an aggressor/passive fill pair.
    ///
    /// @param aggressorEvent the fill event for the aggressor side
    /// @param aggressorCtx the order context for the aggressor
    /// @param restingEvent the fill event for the resting (passive) side
    /// @param restingCtx the order context for the resting order
    /// @param transactTimeMs trade time in epoch milliseconds
    /// @param transType 0=New, 1=Cancel (bust), 2=Replace (correction)
    ///
    /// @return the built `TradeCaptureReport` FIX message
    public Message build(
            final MatchingEvent aggressorEvent, final MutableOrderContext aggressorCtx,
            final MatchingEvent restingEvent,   final MutableOrderContext restingCtx,
            final long transactTimeMs, final int transType) {

        TradeCaptureReport report = new TradeCaptureReport();

        report.set(new TradeReportID(tradeReportIdGenerator.next()));
        report.set(new TradeReportTransType(transType));
        report.set(new LastPx(toDouble(aggressorEvent.fillPrice())));
        report.set(new LastQty(aggressorEvent.fillQuantity()));
        report.set(new TradeDate(toTradeDate(transactTimeMs)));
        LocalDateTime ldt = LocalDateTime.ofInstant(
                Instant.ofEpochMilli(transactTimeMs), ZoneOffset.UTC);
        report.set(new TransactTime(ldt));
        report.set(new NoSides(2));

        // Build aggressor side entry
        TradeCaptureReport.NoSides aggressorGroup = buildSideGroup(aggressorCtx, aggressorEvent);
        report.addGroup(aggressorGroup);

        // Build passive side entry
        TradeCaptureReport.NoSides restingGroup = buildSideGroup(restingCtx, restingEvent);
        report.addGroup(restingGroup);

        return report;
    }

    // --- private helpers ---

    private TradeCaptureReport.NoSides buildSideGroup(
            final MutableOrderContext ctx, final MatchingEvent event) {
        TradeCaptureReport.NoSides group = new TradeCaptureReport.NoSides();
        group.set(new Side(ctx.side() == 0 ? Side.BUY : Side.SELL));
        group.set(new OrderID(Long.toString(ctx.orderId())));
        group.set(new ClOrdID(ctx.clOrdId() != null ? ctx.clOrdId() : ""));
        group.setField(new CumQty(ctx.cumQty()));
        group.setField(new LeavesQty(event.leavesQuantity()));
        if (ctx.account()
                != null && !ctx.account().isEmpty()) {
            group.set(new Account(ctx.account()));
        }
        // T-0028: echo ExecInst (tag 18) parsed flags for the side
        if (ctx.execInst() != ExecInstFlags.NONE) {
            group.setField(new ExecInst(ExecInstFlags.toFixString(ctx.execInst())));
        }
        // Filled or PartialFill
        char ordStatus = event.leavesQuantity() == 0 ? '2' : '1';
        group.setField(new OrdStatus(ordStatus));
        return group;
    }

    private static double toDouble(final long fixedPrice) {
        return fixedPrice / 10_000.0;
    }

    private static String toTradeDate(final long epochMs) {
        LocalDateTime ldt = LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMs), ZoneOffset.UTC);
        return String.format("%04d%02d%02d",
                ldt.getYear(), ldt.getMonthValue(), ldt.getDayOfMonth());
    }
}
