/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.TradingDates;
import com.soliscode.market.api.VenueIds;
import com.soliscode.market.api.features.ExecInstFlags;
import com.soliscode.market.session.artiogen.builder.TradeCaptureReportEncoder;
import com.soliscode.market.session.artiogen.builder.TradeCaptureReportEncoder.SidesGroupEncoder;

/// Artio sibling of the QFJ {@code TradeCaptureReportBuilder} — builds
/// `TradeCaptureReport (35=AE)` messages for drop-copy sessions without
/// depending on QuickFIX/J. Package-private new-class sibling per
/// `docs/tech-design/artio-migration/session-coexistence-shim.md` §3.1;
/// no production bean wiring during T-0133 (the QFJ
/// {@code TradeCaptureReportBuilder} remains live until T-0129's acceptor
/// flip).
///
/// **Output shape.** Returns a populated
/// {@link TradeCaptureReportEncoder} ready for the future
/// `ArtioDropCopyAcceptor` to serialise via the Artio
/// `Session#send` API. Field set mirrors the
/// QFJ-side builder byte-for-byte (tags 571 / 487 / 32 / 31 / 75 / 60 /
/// 552 + per-side 54 / 37 / 11 / 14 / 151 / 1 / 18 / 39).
///
/// Thread safety: session thread (T1) only — no synchronization.
public final class ArtioTradeCaptureReportBuilder {

    @SuppressWarnings("UnusedVariable") // fixed-point scale, reachable once price conversion lands


    private final TradeReportIdGenerator tradeReportIdGenerator;
    private final @Nullable InstrumentService instrumentService;
    private volatile @Nullable TradingDates tradingDates;
    /// T-0307: TrdSubType (829) by mechanism; -1 leaves it off.
    private volatile int orderBookTrdSubType = 1;
    private volatile int rfqTrdSubType = 2;
    private final FixInstrumentFields instrumentFields = new FixInstrumentFields();

    /// Creates a builder backed by the given ID generator.
    ///
    /// @param tradeReportIdGeneratorArg the trade report ID source
    public ArtioTradeCaptureReportBuilder(final TradeReportIdGenerator tradeReportIdGeneratorArg) {
        this(tradeReportIdGeneratorArg, null);
    }

    /// Creates a builder that also writes each instrument's reference data (Feature 041).
    ///
    /// @param tradeReportIdGeneratorArg the trade report ID source
    /// @param instrumentServiceArg      where the instrument's reference data comes from, or `null`
    public ArtioTradeCaptureReportBuilder(final TradeReportIdGenerator tradeReportIdGeneratorArg,
            final @Nullable InstrumentService instrumentServiceArg) {
        this.tradeReportIdGenerator = tradeReportIdGeneratorArg;
        this.instrumentService = instrumentServiceArg;
    }

    /// Feature 041: the Instrument component's reference fields for the instrument with `symbol`.
    private void reference(final TradeCaptureReportEncoder encoder, final String symbol) {
        if (instrumentService == null) {
            return;
        }
        Instrument instrument = instrumentService.findInstrumentBySymbol(symbol).orElse(null);
        if (instrument != null) {
            instrumentFields.reference(encoder.instrument(), instrument.reference());
        }
    }

    /// Builds a `TradeCaptureReport` from an aggressor/passive fill pair.
    ///
    /// @param aggressorEvent the fill event for the aggressor side
    /// @param aggressorCtx   the order context for the aggressor
    /// @param restingEvent   the fill event for the resting (passive) side
    /// @param restingCtx     the order context for the resting order
    /// @param transactTimeMs trade time in epoch milliseconds
    /// @param transType      0=New, 1=Cancel (bust), 2=Replace (correction)
    /// @return populated encoder
    TradeCaptureReportEncoder build(
            final MatchingEvent aggressorEvent, final MutableOrderContext aggressorCtx,
            final MatchingEvent restingEvent,   final MutableOrderContext restingCtx,
            final long transactTimeMs, final int transType) {

        TradeCaptureReportEncoder encoder = new TradeCaptureReportEncoder();
        encoder.tradeReportID(tradeReportIdGenerator.next());
        encoder.tradeReportTransType(transType);
        final long lastPx = aggressorEvent.fillPrice();
        encoder.lastPx(PriceScale.mantissa(lastPx), PriceScale.exponent(lastPx));
        encoder.lastQty(aggressorEvent.fillQuantity(), 0);
        encoder.tradeDate(tradeDate(aggressorCtx.instrumentId(), transactTimeMs).getBytes(StandardCharsets.US_ASCII));
        encoder.transactTime(toUtcTimestamp(transactTimeMs).getBytes(StandardCharsets.US_ASCII));
        encoder.previouslyReported(false);
        // FIX 4.4 requires the Instrument component (tag 55 Symbol) on
        // TradeCaptureReport. The QFJ-side builder skips it because
        // QuickFIX/J doesn't validate required fields at encode time;
        // Artio's strict encoder rejects messages missing it.
        // Symbol comes from the aggressor context (passive side carries
        // the same symbol by construction in CLOB matching).
        encoder.instrument().symbol(aggressorCtx.symbol());
        reference(encoder, aggressorCtx.symbol());

        SidesGroupEncoder aggressorGroup = encoder.sidesGroup(2);
        populateSideGroup(aggressorGroup, aggressorCtx, aggressorEvent);
        SidesGroupEncoder restingGroup = aggressorGroup.next();
        populateSideGroup(restingGroup, restingCtx, restingEvent);

        return encoder;
    }

    private static void populateSideGroup(final SidesGroupEncoder group,
                                          final MutableOrderContext ctx,
                                          final MatchingEvent event) {
        // T-0134: emit FIX 4.4 Side wire value ('1'=Buy, '2'=Sell) from
        // the market's 0-based domainSide (0=Buy, 1=Sell). Previously
        // emitted `54=0` for Buy (undefined in FIX 4.4) and `54=1` for
        // Sell (means Buy to a compliant decoder).
        group.side(ctx.side() == 0 ? '1' : '2');
        group.orderID(Long.toString(ctx.orderId()));
        // T-0387: the ClOrdID the fill's ExecutionReport carries.
        group.clOrdID(ctx.reportedClOrdId(event));
        if (ctx.account() != null && !ctx.account().isEmpty()) {
            group.account(ctx.account());
        }
        // T-0028: echo ExecInst (tag 18) parsed flags for the side.
        if (ctx.execInst() != ExecInstFlags.NONE) {
            group.execInst(ExecInstFlags.toFixString(ctx.execInst()));
        }
        // OrdStatus (39) + CumQty (14) + LeavesQty (151) are NOT in the
        // FIX 4.4 standard NoSides group definition — the QFJ-side
        // [TradeCaptureReportBuilder#buildSideGroup] sets them via
        // `group.setField(...)` (writes unknown-to-the-dictionary fields).
        // The Artio strict encoder has no setter for them and they're
        // dropped here. Behavioural divergence noted in the T-0133
        // closure entry; tests assert on Side / OrderID / ClOrdID parity
        // only — same as the QFJ-side test.
        // event is unused but kept in the signature to keep the call site
        // shape identical to the QFJ-side builder for future T-0129
        // wiring.
        if (event.leavesQuantity() < 0) {
            throw new IllegalStateException("leavesQuantity cannot be negative");
        }
    }

    /// T-0307 (ADR 049): the TrdSubType (829) of each mechanism's reports, from
    /// `market.drop-copy.trd-sub-type.order-book` and `.rfq`; -1 leaves 829 off.
    ///
    /// @param orderBook the order book's value
    /// @param rfq the RFQ's value
    public void setTrdSubTypes(final int orderBook, final int rfq) {
        this.orderBookTrdSubType = orderBook;
        this.rfqTrdSubType = rfq;
    }

    /// T-0291: sets where the trading date comes from; without it, a trade is dated by its UTC
    /// calendar date.
    ///
    /// @param tradingDatesArg the instruments' trading dates
    public void setTradingDates(final @Nullable TradingDates tradingDatesArg) {
        this.tradingDates = tradingDatesArg;
    }

    /// `TradeDate (75)`: the trade's trading date (T-0291), which for a session that opens the
    /// evening before its date is not the calendar date; the UTC date without trading dates.
    private String tradeDate(final int instrumentId, final long epochMs) {
        TradingDates dates = tradingDates;
        if (dates == null || instrumentId < 0) {
            return toTradeDate(epochMs);
        }
        return dates.tradingDateAt(instrumentId, Instant.ofEpochMilli(epochMs))
                .format(DateTimeFormatter.BASIC_ISO_DATE);
    }

    private int instrumentIdOf(final String symbol) {
        return instrumentService == null ? -1 : instrumentService.resolveInstrumentId(symbol);
    }

    private static String toTradeDate(final long epochMs) {
        LocalDateTime ldt = LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMs), ZoneOffset.UTC);
        return String.format("%04d%02d%02d",
                ldt.getYear(), ldt.getMonthValue(), ldt.getDayOfMonth());
    }

    /// Encodes `transactTimeMs` as the FIX 4.4 UTC-timestamp ASCII form
    /// `YYYYMMDD-HH:mm:ss.SSS`. Mirrors the QFJ `TransactTime(LocalDateTime)`
    /// formatter.
    private static String toUtcTimestamp(final long epochMs) {
        LocalDateTime ldt = LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMs), ZoneOffset.UTC);
        return String.format("%04d%02d%02d-%02d:%02d:%02d.%03d",
                ldt.getYear(), ldt.getMonthValue(), ldt.getDayOfMonth(),
                ldt.getHour(), ldt.getMinute(), ldt.getSecond(),
                ldt.getNano() / 1_000_000);
    }

    /// Builds a `TradeCaptureReport` from a pre-paired immutable
    /// [DropCopyTradeRecord]. Called from `DropCopyConsumerThread` on
    /// the consumer thread (Artio encoders carry their own backing
    /// buffer and are not safe to share across threads).
    ///
    /// T-0129 slice 4c2g — replaces the QFJ-side `Session.sendToTarget`
    /// path with `Session.trySend(encoder)`.
    ///
    /// @param record the paired trade record
    /// @return populated encoder ready for `Session.trySend`
    public TradeCaptureReportEncoder build(final DropCopyTradeRecord record) {
        return build(record, 0);
    }

    /// T-0313 (RQ-13, Feature 011 design "Disclosure models"): as [#build(DropCopyTradeRecord)], the copy
    /// for a drop-copy session of firm `recipientFirmId`. On an anonymous record, the side that isn't
    /// that firm's goes without its Account and ClOrdID; a self-trade's copy keeps both. Sessions with no
    /// firm all share firm 0, so a firm-0 session's copy shows neither side's.
    ///
    /// @param record the paired trade record
    /// @param recipientFirmId the firm of the drop-copy session the copy goes to
    /// @return populated encoder ready for `Session.trySend`
    public TradeCaptureReportEncoder build(final DropCopyTradeRecord record, final int recipientFirmId) {
        TradeCaptureReportEncoder encoder = new TradeCaptureReportEncoder();
        encoder.tradeReportID(tradeReportIdGenerator.next());
        encoder.tradeReportTransType(record.transType());
        final long lastPx = record.lastPrice();
        encoder.lastPx(PriceScale.mantissa(lastPx), PriceScale.exponent(lastPx));
        encoder.lastQty(record.lastQuantity(), 0);
        encoder.tradeDate(tradeDate(instrumentIdOf(record.symbol()), record.transactTimeMs())
                .getBytes(StandardCharsets.US_ASCII));
        encoder.transactTime(toUtcTimestamp(record.transactTimeMs()).getBytes(StandardCharsets.US_ASCII));
        encoder.previouslyReported(false);
        // T-0307 (ADR 049): every report says its mechanism (TrdType 0, TrdSubType the venue's value),
        // and the id both sides share in TrdMatchID; an RFQ report carries the trade id its
        // ExecutionReports carry in SecondaryExecID. TradeReportID stays the one counter (DC-13).
        encoder.trdType(0);
        int subType = record.mechanism() == DropCopyTradeRecord.RFQ ? rfqTrdSubType : orderBookTrdSubType;
        if (subType >= 0) {
            encoder.trdSubType(subType);
        }
        if (record.matchId() != 0L) {
            // T-0511: a book trade of the matching cluster has a log incarnation, and its id is the
            // same text as on its ExecutionReports.
            encoder.trdMatchID(record.matchIncarnation() != 0L
                    ? VenueIds.tradeId(record.matchIncarnation(), record.matchId())
                    : Long.toString(record.matchId()));
        }
        if (record.secondaryExecId() != 0L) {
            encoder.secondaryExecID(Long.toString(record.secondaryExecId()));
        }
        encoder.instrument().symbol(record.symbol());
        reference(encoder, record.symbol());

        SidesGroupEncoder aggressorGroup = encoder.sidesGroup(2);
        populateSideGroup(aggressorGroup, record.aggressorSide(), hidden(record, record.aggressorFirmId(),
                recipientFirmId));
        SidesGroupEncoder restingGroup = aggressorGroup.next();
        populateSideGroup(restingGroup, record.passiveSide(), hidden(record, record.passiveFirmId(),
                recipientFirmId));
        return encoder;
    }

    /// T-0313: whether a side's ClOrdID and Account are left out of the copy for `recipientFirmId`.
    private static boolean hidden(final DropCopyTradeRecord record, final int sideFirmId,
                                  final int recipientFirmId) {
        return record.anonymous() && (sideFirmId != recipientFirmId || recipientFirmId == 0);
    }

    private static void populateSideGroup(final SidesGroupEncoder group,
                                          final DropCopyTradeRecord.DropCopySideSnapshot side,
                                          final boolean hidden) {
        group.side(side.side() == 0 ? '1' : '2');
        group.orderID(side.orderIdText() != null ? side.orderIdText() : Long.toString(side.orderId()));
        // T-0313: the other side of an anonymous RFQ trade goes without its ClOrdID and Account.
        group.clOrdID(!hidden && side.clOrdId() != null ? side.clOrdId() : "");
        if (!hidden && side.account() != null && !side.account().isEmpty()) {
            group.account(side.account());
        }
        if (side.execInstFlags() != ExecInstFlags.NONE) {
            group.execInst(ExecInstFlags.toFixString(side.execInstFlags()));
        }
    }
}
