/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.function.LongSupplier;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.InstrumentReference;
import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.PegType;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.RefusalReason;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.api.VenueClockAware;
import com.soliscode.market.api.VenueIds;
import com.soliscode.market.api.features.ExecInstFlags;
import com.soliscode.market.api.fixoe.spi.OeExecType;
import com.soliscode.market.api.fixoe.spi.OeOrdStatus;
import com.soliscode.market.api.fixoe.spi.OeSide;
import com.soliscode.market.session.artiogen.builder.ExecutionReportEncoder;
import com.soliscode.market.session.fixoe.MutableOeExecReportView;

/// Artio sibling of the QFJ {@code ExecutionReportBuilder} — builds
/// `ExecutionReport (35=8)` messages without depending on QuickFIX/J.
/// Package-private new-class sibling per
/// `docs/tech-design/artio-migration/session-coexistence-shim.md` §3.1;
/// no production bean wiring during T-0133 (the QFJ
/// {@code ExecutionReportBuilder} remains the live builder until T-0129's
/// acceptor flip).
///
/// **Output shape.** Each `build*` method returns a populated
/// {@link ExecutionReportEncoder} ready for the future `ArtioSessionHandler`
/// to serialise via the Artio {@code Session#send} API.
/// Returns `@Nullable` from [#build] on duplicate-event-filter rejects,
/// matching the QFJ-side contract.
///
/// **Field set parity.** Mirrors the QFJ {@code ExecutionReportBuilder} byte-for-byte
/// for fields declared in the FIX 4.4 dictionary:
///   - Standard fields: OrderID (37), ExecID (17), ExecType (150),
///     OrdStatus (39), ClOrdID (11), OrigClOrdID (41), Symbol (55),
///     Side (54), HandlInst (21), OrdType (40), OrderQty (38),
///     Price (44), TimeInForce (59), StopPx (99), ExpireDate (432),
///     TransactTime (60), CumQty (14), LeavesQty (151), LastPx (31),
///     LastQty (32), AvgPx (6), Account (1), ExecInst (18), Text (58),
///     ExecRefID (19), MassStatusReqID (584).
///
/// **Behavioural divergences from the QFJ-side (FIX 4.4 dictionary
/// limits):**
///   - Tag 1094 (PegPriceType) and 1096 (PegLimitPrice) were
///     introduced in FIX 5.0 and are not in the FIX 4.4 dictionary;
///     the Artio strict encoder has no setter for them. The QFJ-side
///     writes them via `setString(1094, ...)` / `setDouble(1096, ...)`
///     (unknown-to-the-dictionary fields). PegOffsetValue (211) is in
///     FIX 4.4 via the `PegInstructions` component and IS set on the
///     Artio side. T-0027/T-0030 may revisit when the peg path lands.
///   - Tag 1003 (TradeReportID echoed on ER for bust/correct lookup)
///     is non-standard FIX 4.4; QFJ writes it via `setString(1003, ...)`.
///     The Artio sibling drops it; bust/correct lookup happens via
///     ExecRefID (19) instead, which is in FIX 4.4.
///
/// Thread safety: session thread (T1) only — no synchronization.
public final class ArtioExecutionReportBuilder implements VenueClockAware {

    // SBE ExecType wire values (mirror com.soliscode.market.api.ExecType)
    /// T-0269: the bit that sets a derived `ExecID` above every counter-issued one.
    private static final long DERIVED_EXEC_ID = 1L << 62;
    private static final int STREAM_SHARD_SHIFT = 48;
    private static final long STREAM_RECORD_MASK = (1L << STREAM_SHARD_SHIFT) - 1;
    private static final int EXEC_NEW           = 0;
    private static final int EXEC_PARTIAL_FILL  = 1;
    private static final int EXEC_FILL          = 2;
    private static final int EXEC_CANCELLED     = 3;
    private static final int EXEC_REJECTED      = 4;
    /// `OrdRejReason (103) = 99`: other (F-001 Rule 12). The reason is in `Text (58)`.
    private static final int ORD_REJ_REASON_OTHER = 99;
    private static final int EXEC_REPLACE       = 5;
    private static final int EXEC_EXPIRED       = 6;
    private static final int EXEC_BUST_CANCEL   = 7;
    private static final int EXEC_BUST_CORRECT  = 8;

    // FIX 4.4 ExecType chars
    private static final char FIX_EXEC_NEW            = '0';
    private static final char FIX_EXEC_TRADE          = 'F';
    private static final char FIX_EXEC_CANCELLED      = '4';
    private static final char FIX_EXEC_REJECTED       = '8';
    private static final char FIX_EXEC_REPLACE        = '5';
    private static final char FIX_EXEC_EXPIRED        = 'C';
    private static final char FIX_EXEC_TRADE_CANCEL   = 'H';
    private static final char FIX_EXEC_TRADE_CORRECT  = 'G';
    /// T-0045 — `ExecType=9 (Suspended)` for session-side parked orders.
    private static final char FIX_EXEC_SUSPENDED      = '9';

    // FIX 4.4 OrdStatus chars
    private static final char FIX_ORDSTATUS_NEW           = '0';
    private static final char FIX_ORDSTATUS_PARTIAL       = '1';
    private static final char FIX_ORDSTATUS_FILLED        = '2';
    private static final char FIX_ORDSTATUS_CANCELLED     = '4';
    private static final char FIX_ORDSTATUS_REJECTED      = '8';
    private static final char FIX_ORDSTATUS_REPLACED      = '5';
    private static final char FIX_ORDSTATUS_EXPIRED       = 'C';
    /// T-0045 — `OrdStatus=9 (Suspended)`.
    private static final char FIX_ORDSTATUS_SUSPENDED     = '9';

    private final ExecIdGenerator execIdGenerator;
    private final DuplicateEventFilter duplicateEventFilter;
    private final InstrumentService instrumentService;
    private final LastTradePriceCache lastTradePriceCache;
    /// Feature 041: writes the Instrument component's reference fields.
    private final FixInstrumentFields instrumentFields = new FixInstrumentFields();

    // Per-session rate-limit context — set by the session handler at Logon.
    private @Nullable SessionRateLimitContext sessionRateLimitCtx;
    private @Nullable String resolvedRequest;
    /// A live fill updates the last-trade price at once (one object: the route allocates nothing).
    private final LastTradeUpdates liveTrades = this::lastTrade;

    // Source of TransactTime (60); replaceable so the wire-parity test can hold it fixed.
    private LongSupplier clock = VenueClock.SYSTEM::millis;

    /// Creates a builder wired to the given session-layer components.
    ///
    /// @param execIdGeneratorArg     generator for assigning ExecID values
    /// @param duplicateEventFilterArg filter for detecting duplicate events
    /// @param instrumentServiceArg   registry for instrument lookups
    /// @param lastTradePriceCacheArg cache for recording last trade prices
    public ArtioExecutionReportBuilder(
            final ExecIdGenerator execIdGeneratorArg,
            final DuplicateEventFilter duplicateEventFilterArg,
            final InstrumentService instrumentServiceArg,
            final LastTradePriceCache lastTradePriceCacheArg) {
        this.execIdGenerator = execIdGeneratorArg;
        this.duplicateEventFilter = duplicateEventFilterArg;
        this.instrumentService = instrumentServiceArg;
        this.lastTradePriceCache = lastTradePriceCacheArg;
    }

    /// Replaces the clock behind `TransactTime (60)`. Test-only.
    ///
    /// @param clockArg epoch-millisecond clock
    void setClock(final LongSupplier clockArg) {
        this.clock = clockArg;
    }

    /// T-0218: has `TransactTime (60)` and the other business timestamps on reports carry venue
    /// time (the system clock until set).
    ///
    /// @param venueClock the venue clock
    @Override
    public void setVenueClock(final VenueClock venueClock) {
        this.clock = venueClock::millis;
    }

    /// T-0269 (ADR 043): the `ExecID` of the report of an event. An event of the matching cluster's
    /// output streams has one of its own, the same in every process that reports it
    /// ([MatchingEvent#streamEventId], above every counter-issued id); elsewhere the counter issues
    /// it.
    ///
    /// @param event the event reported
    /// @param counter issues the id of an event without one
    /// @return the `ExecID`
    static String derivedExecId(final MatchingEvent event, final ExecIdGenerator counter) {
        long stream = event.streamEventId();
        if (stream == 0L) {
            return counter.next();
        }
        long incarnation = event.logIncarnation();
        if (incarnation == 0L) {
            // Topologies B and C, until ADR 054's step 9 retires them: no log incarnation.
            return Long.toString(DERIVED_EXEC_ID | stream);
        }
        // T-0511: the record's identity, so a log that is emptied or restored never repeats one. The
        // stream id holds 48 bits of the record number (ADR 043); the text has room for 56.
        return VenueIds.execId(incarnation, (int) (stream >>> STREAM_SHARD_SHIFT) - 1, stream & STREAM_RECORD_MASK);
    }

    /// T-0511 (ADR 054): the text of a book trade's id on a FIX report: the log incarnation and the
    /// fill id ([VenueIds#tradeId]) for an event of the matching cluster, the fill id's decimal
    /// elsewhere.
    ///
    /// @param event a fill's event
    /// @return the trade id's text
    static String tradeIdText(final MatchingEvent event) {
        long incarnation = event.logIncarnation();
        return incarnation != 0L ? VenueIds.tradeId(incarnation, event.fillId()) : Long.toString(event.fillId());
    }

    private String execIdFor(final MatchingEvent event) {
        return derivedExecId(event, execIdGenerator);
    }

    /// T-0219 — Runs the duplicate-event filter for an event this builder does not report (a
    /// refused cancel or cancel/replace, which the caller answers with a cancel reject).
    ///
    /// @param event the matching event
    /// @param shardId the matching shard the event came from
    /// @return `false` if the event was already seen and must be ignored
    public boolean acceptOnce(final MatchingEvent event, final int shardId) {
        return duplicateEventFilter.accept(event, shardId);
    }

    void setSessionRateLimitCtx(final @Nullable SessionRateLimitContext ctx) {
        this.sessionRateLimitCtx = ctx;
    }

    /// Builds an `ExecutionReport` from the given event + order
    /// context. Returns `null` on duplicate-filter reject, matching the
    /// QFJ-side contract.
    ///
    /// @param event   the matching event
    /// @param ctx     the order context
    /// @param shardId the matching shard that produced this event
    /// @return populated encoder, or `null` for a duplicate event
    @Nullable
    ExecutionReportEncoder build(final MatchingEvent event, final MutableOrderContext ctx, final int shardId) {
        if (!applyEvent(event, ctx, shardId, true, liveTrades)) {
            return null;
        }
        final int execType = event.execType();
        final boolean isBustOrCorrect = execType == EXEC_BUST_CANCEL || execType == EXEC_BUST_CORRECT;

        final long leavesQty = isBustOrCorrect ? ctx.leavesQty() : reportedLeavesQty(execType, event);

        ExecutionReportEncoder encoder = new ExecutionReportEncoder();
        encoder.orderID(Long.toString(ctx.orderId()));
        encoder.execID(execIdFor(event));
        encoder.execType(mapExecType(execType));
        encoder.ordStatus(deriveOrdStatus(execType, leavesQty, ctx.cumQty()));
        encoder.clOrdID(ctx.reportedClOrdId(event));
        final String origClOrdId = origClOrdIdFor(execType, ctx);
        if (origClOrdId != null) {
            encoder.origClOrdID(origClOrdId);
        }
        if (isBustOrCorrect) {
            encoder.execRefID(Long.toString(event.fillId()));
        }
        populateInstrumentAndOrderShape(encoder, ctx, leavesQty);
        encodeFill(encoder, event, ctx, isBustOrCorrect);
        encodeText(encoder, event, ctx);
        return encoder;
    }

    /// [#build]'s fill fields: LastPx, LastQty, AvgPx and TradeReportID, or AvgPx 0 for no fill.
    private void encodeFill(final ExecutionReportEncoder encoder, final MatchingEvent event,
            final MutableOrderContext ctx, final boolean isBustOrCorrect) {
        if (event.fillQuantity() <= 0) {
            encoder.avgPx(0, 0);
            return;
        }
        final long lastPx = event.fillPrice();
        encoder.lastPx(PriceScale.mantissa(lastPx), PriceScale.exponent(lastPx));
        encoder.lastQty(event.fillQuantity(), 0);
        final long avgPx = computeAvgPxFixed(ctx);
        encoder.avgPx(PriceScale.mantissa(avgPx), PriceScale.exponent(avgPx));
        // T-0129 slice 4c2e — fillId echoed on TradeReportID (571,
        // standard FIX 4.4) so tests / bust/correct lookups can
        // correlate. The QFJ-side wrote this to tag 1003 (non-standard
        // alias); tests on the Artio path read tag 571 instead.
        if (event.fillId() != 0 && !isBustOrCorrect) {
            encoder.tradeReportID(tradeIdText(event));
        }
    }

    /// [#build]'s Text and OrdRejReason: the session's cancel text, then the venue's reason.
    private static void encodeText(final ExecutionReportEncoder encoder, final MatchingEvent event,
            final MutableOrderContext ctx) {
        final int execType = event.execType();
        // T-0046: stamp the session-originated cancel text (e.g.
        // "CINB: no longer at best") on the terminal ER ExecType=4.
        if (execType == EXEC_CANCELLED && ctx.cancelText() != null) {
            encoder.text(ctx.cancelText());
            ctx.setCancelText(null);
        }
        final String venueText = venueReasonText(event);
        if (venueText != null) {
            encoder.text(venueText);
            if (execType == EXEC_REJECTED) {
                encoder.ordRejReason(ORD_REJ_REASON_OTHER);
            }
        }
    }

    /// T-0378 — Applies an event the start-up rebuild reads again (one the previous run reported)
    /// to the order's context: its fills, leaves and closed status, as [#build] does, but it leaves
    /// the order's pending request, its terms and its flags alone. A confirmation carries nothing
    /// that ties it to a request, and the rebuild applies the previous run's events to contexts
    /// replayed to their final state, so an earlier replace's confirmation would be taken for the
    /// request pending now. What the previous run resolved is in the context log already.
    ///
    /// @param event the matching event
    /// @param ctx the order's context
    ///
    /// T-0182: the last-trade price is not updated. A fill's goes to `lastTrades`, to be applied later
    /// ([#lastTrade]).
    public void rebuild(final MatchingEvent event, final MutableOrderContext ctx,
            final LastTradeUpdates lastTrades) {
        applyEvent(event, ctx, 0, false, lastTrades);
    }

    /// Updates an instrument's last-trade price from an order's fill, if the venue has the instrument.
    ///
    /// @param instrumentId the instrument
    /// @param price the fill's price
    public void lastTrade(final int instrumentId, final long price) {
        Instrument instCfg = instrumentService.findInstrument(instrumentId).orElse(null);
        if (instCfg != null) {
            lastTradePriceCache.updateClob(instCfg.id(), price);
        }
    }

    /// Takes the last-trade update of each fill applied.
    @FunctionalInterface
    public interface LastTradeUpdates {

        /// A fill's update.
        ///
        /// @param instrumentId the instrument
        /// @param price the fill's price
        void lastTrade(int instrumentId, long price);
    }

    /// T-0378 — The `ClOrdID` of the pending request the last event applied resolved (its
    /// confirmation), or `null` if it resolved none. The caller records the end
    /// ([OrderContextStore#requestEnded]) after anything else the event makes it record (a replace's
    /// terms), so a restart between the two finds the request and resolves it again.
    ///
    /// @return the resolved request's `ClOrdID`, or `null`
    public @Nullable String resolvedRequest() {
        return resolvedRequest;
    }

    /// Applies a matching event's side effects to the order's context, once: the duplicate
    /// filter, fill tracking, the last-trade price, the order-to-trade monitor and the
    /// pending-replace flag. Shared by the dialect-plugin path ([#fill]) and the generated-codec
    /// path ([#build]).
    ///
    /// @param resolveRequests T-0378: whether the event may resolve the order's pending request
    ///        (apply a replace's terms, clear the request and its flags); only on the live route,
    ///        not in the start-up rebuild ([#rebuild]) nor on a spare while it follows its active,
    ///        which takes requests' ends from the active's journal
    /// @param lastTrades takes a fill's last-trade update
    /// @return `false` if the event is a duplicate and must not be reported
    private boolean applyEvent(final MatchingEvent event, final MutableOrderContext ctx, final int shardId,
                               final boolean resolveRequests, final LastTradeUpdates lastTrades) {
        resolvedRequest = null;
        if (!duplicateEventFilter.accept(event, shardId)) {
            return false;
        }

        final int execType = event.execType();

        // Update fill tracking (identical to QFJ-side).
        if (event.fillQuantity() > 0) {
            trackFill(event, ctx, execType, lastTrades);
        }
        if (resolveRequests && isResolution(execType)) {
            ctx.setPendingReplace(false);
        }
        recordClosedStatus(ctx, execType);
        resolvePendingRequest(event, ctx, execType, resolveRequests);
        return true;
    }

    /// [#applyEvent]'s fill tracking: a bust cancel takes the fill back, a fill adds to the order
    /// and is the instrument's last trade and a trade for the order-to-trade ratio, and a bust
    /// correct changes neither.
    private void trackFill(final MatchingEvent event, final MutableOrderContext ctx, final int execType,
            final LastTradeUpdates lastTrades) {
        if (execType == EXEC_BUST_CANCEL) {
            ctx.reverseFill(event.fillQuantity(), event.fillPrice());
            return;
        }
        if (execType == EXEC_BUST_CORRECT) {
            return;
        }
        ctx.addFill(event.fillQuantity(), event.fillPrice());
        lastTrades.lastTrade(ctx.instrumentId(), event.fillPrice());
        if (sessionRateLimitCtx != null && sessionRateLimitCtx.otrMonitor() != null) {
            sessionRateLimitCtx.otrMonitor().recordTrade();
        }
    }

    /// Whether an execution type ends a pending replace: a fill, cancel, reject, replace or expiry.
    private static boolean isResolution(final int execType) {
        return execType == EXEC_FILL
                || execType == EXEC_CANCELLED
                || execType == EXEC_REJECTED
                || execType == EXEC_REPLACE
                || execType == EXEC_EXPIRED;
    }

    /// T-0214: remember how the order ended, for the status a later cancel reject reports.
    private static void recordClosedStatus(final MutableOrderContext ctx, final int execType) {
        if (execType == EXEC_CANCELLED) {
            ctx.setClosedStatus(MutableOrderContext.CLOSED_CANCELLED);
        } else if (execType == EXEC_EXPIRED) {
            ctx.setClosedStatus(MutableOrderContext.CLOSED_EXPIRED);
        } else if (execType == EXEC_REJECTED) {
            // T-0219: refusals of a cancel or replace never reach this builder, so this is the
            // order itself being rejected on entry.
            ctx.setClosedStatus(MutableOrderContext.CLOSED_REJECTED);
        }
    }

    /// The order's pending request, resolved by the event that applies it.
    private void resolvePendingRequest(final MatchingEvent event, final MutableOrderContext ctx, final int execType,
            final boolean resolveRequests) {
        // T-0219: a pending request is resolved by the event that applies it. Anything else
        // (a fill, an unsolicited cancel) leaves it pending: the matching engine will refuse
        // it, and that refusal answers the participant.
        MutableOrderContext.PendingRequest pending = ctx.pendingRequest();
        // T-0286: a confirmed replace gives the order the request's terms (its quantity, price,
        // time in force, ...) and the leaves the engine reports, so that what the session layer
        // checks (a cancel's "already terminal", the open-order queries) agrees with matching.
        // Without the request (the start-up rebuild, a spare following its active) the terms come
        // from the context log or the session journal instead.
        if (execType == EXEC_REPLACE) {
            if (resolveRequests && pending != null && pending.cancelReplace()) {
                OrderContext replacement = pending.replacement();
                if (replacement != null) {
                    ctx.applyTerms(replacement);
                }
            }
            ctx.replaced(event.leavesQuantity());
        }
        if (resolveRequests && pending != null
                && ((execType == EXEC_REPLACE && pending.cancelReplace())
                    || (execType == EXEC_CANCELLED && !pending.cancelReplace()))) {
            ctx.clearPendingRequest();
            resolvedRequest = pending.requestClOrdId();
        }
    }

    /// Fills `view` with the `ExecutionReport` for a matching event, for the session's dialect
    /// plugin to encode (F-040 / ADR-036). Applies the event's side effects exactly as [#build]
    /// does; a caller uses one or the other for an event, never both.
    ///
    /// @param event the matching event
    /// @param ctx the order's context
    /// @param shardId the matching shard the event came from
    /// @param view the reusable view to fill
    /// @return `false` if the event is a duplicate and nothing must be sent
    public boolean fill(final MatchingEvent event, final MutableOrderContext ctx, final int shardId,
                        final MutableOeExecReportView view) {
        return fill(event, ctx, shardId, view, true);
    }

    /// As [#fill(MatchingEvent, MutableOrderContext, int, MutableOeExecReportView)], saying whether
    /// the event may resolve the order's pending request (T-0378: not on a spare while it follows
    /// its active).
    ///
    /// @param event the matching event
    /// @param ctx the order's context
    /// @param shardId the matching shard the event came from
    /// @param view the reusable view to fill
    /// @param resolveRequests whether the event may resolve the order's pending request
    /// @return `false` if the event is a duplicate and nothing must be sent
    public boolean fill(final MatchingEvent event, final MutableOrderContext ctx, final int shardId,
                        final MutableOeExecReportView view, final boolean resolveRequests) {
        if (!applyEvent(event, ctx, shardId, resolveRequests, liveTrades)) {
            return false;
        }
        render(event, ctx, view);
        return true;
    }

    /// T-0513 (ADR 056, section 5): fills `view` with the `ExecutionReport` of an event that is
    /// sent again, from a context that is the order right after the event (a replica's report
    /// tail has it). Nothing is applied: the context already holds the event, and it is not the
    /// gateway's own context of the order.
    ///
    /// @param event the matching event, with its record's identity
    /// @param after the order right after the event
    /// @param view the reusable view to fill
    public void fillAgain(final MatchingEvent event, final MutableOrderContext after,
            final MutableOeExecReportView view) {
        render(event, after, view);
    }

    /// The report of an event, from a context that holds it.
    private void render(final MatchingEvent event, final MutableOrderContext ctx, final MutableOeExecReportView view) {
        final int execType = event.execType();
        final boolean isBustOrCorrect = execType == EXEC_BUST_CANCEL || execType == EXEC_BUST_CORRECT;
        final long leavesQty = isBustOrCorrect ? ctx.leavesQty() : reportedLeavesQty(execType, event);

        view.reset();
        view.orderId(ctx.orderId());
        view.execId(execIdFor(event));
        view.execType(oeExecType(mapExecType(execType)));
        view.ordStatus(oeOrdStatus(deriveOrdStatus(execType, leavesQty, ctx.cumQty())));
        view.clOrdId(ctx.reportedClOrdId(event));
        final String origClOrdId = origClOrdIdFor(execType, ctx);
        if (origClOrdId != null) {
            view.origClOrdId(origClOrdId);
        }
        if (isBustOrCorrect) {
            view.execRefId(event.fillId());
        }
        fillInstrumentAndOrderShape(view, ctx, leavesQty);
        if (event.fillQuantity() > 0) {
            view.fill(event.fillPrice(), event.fillQuantity());
            view.avgPx(computeAvgPxFixed(ctx));
            if (event.fillId() != 0 && !isBustOrCorrect) {
                view.tradeReportId(event.fillId());
                view.tradeIncarnation(event.logIncarnation());
            }
        }
        fillText(view, event, ctx);
    }

    /// [#fill]'s Text and OrdRejReason: the session's cancel text, then the venue's reason.
    private static void fillText(final MutableOeExecReportView view, final MatchingEvent event,
            final MutableOrderContext ctx) {
        final int execType = event.execType();
        if (execType == EXEC_CANCELLED && ctx.cancelText() != null) {
            view.text(ctx.cancelText());
            ctx.setCancelText(null);
        }
        final String venueText = venueReasonText(event);
        if (venueText != null) {
            view.text(venueText);
            if (execType == EXEC_REJECTED) {
                view.ordRejReason(ORD_REJ_REASON_OTHER);
            }
        }
    }

    /// The `LeavesQty (151)` a report carries (T-0227): the event's, except that an order that
    /// has ended without being filled (cancelled, rejected or expired) has nothing left open,
    /// so the report says 0 whatever the event carries. `OrderQty` less `CumQty` is what was
    /// cancelled.
    ///
    /// @param execType the event's execution type
    /// @param event the matching event
    /// @return the quantity still open for execution
    static long reportedLeavesQty(final int execType, final MatchingEvent event) {
        return execType == EXEC_CANCELLED || execType == EXEC_REJECTED || execType == EXEC_EXPIRED
                ? 0L : event.leavesQuantity();
    }

    /// The `Text (58)` for an order the matching engine turned away or cancelled for lack of
    /// room in the book (T-0222), or `null` when the event carries no such reason. Refusals of
    /// a cancel or cancel/replace are answered elsewhere and never reach this builder.
    ///
    /// @param event the matching event
    /// @return the text to report, or `null`
    static @Nullable String venueReasonText(final MatchingEvent event) {
        final int execType = event.execType();
        if (event.isRequestRefusal() || (execType != EXEC_REJECTED && execType != EXEC_CANCELLED)) {
            return null;
        }
        return switch (RefusalReason.fromWire(event.refusalReason())) {
            case PRICE_LEVEL_LIMIT -> execType == EXEC_REJECTED
                    ? "Price level limit reached for this instrument"
                    : "Remainder cancelled: price level limit reached for this instrument";
            case ORDER_CAPACITY -> execType == EXEC_REJECTED
                    ? "Order capacity reached for this instrument"
                    : "Remainder cancelled: order capacity reached for this instrument";
            case BOOK_INVARIANT -> "Order cancelled by the venue: order book check";
            case COMMAND_RANGE -> "Order rejected: the matching shard takes no more orders (command range used up)";
            default -> null;
        };
    }

    /// Fills `view` with an order-status `ExecutionReport` (the answer to a mass status request).
    ///
    /// @param ctx the order's context
    /// @param massStatusReqId the request's id, echoed on the report
    /// @param view the reusable view to fill
    public void fillOrderStatus(final MutableOrderContext ctx, final String massStatusReqId,
                                final MutableOeExecReportView view) {
        final long leavesQty = ctx.leavesQty();
        final long cumQty = ctx.cumQty();
        view.reset();
        view.orderId(ctx.orderId());
        view.execId(execIdGenerator.next());
        view.execType(OeExecType.ORDER_STATUS);
        view.ordStatus(ctx.isSuspended()
                ? OeOrdStatus.SUSPENDED
                : oeOrdStatus(deriveOrderStatusForStatus(leavesQty, cumQty)));
        view.clOrdId(ctx.lastAcceptedClOrdId());
        fillInstrumentAndOrderShape(view, ctx, leavesQty);
        view.avgPx(cumQty > 0 ? computeAvgPxFixed(ctx) : 0);
        view.massStatusReqId(massStatusReqId);
    }

    /// Fills `view` with the `ExecutionReport` announcing that an order is suspended.
    ///
    /// @param ctx the order's context
    /// @param view the reusable view to fill
    public void fillSuspended(final MutableOrderContext ctx, final MutableOeExecReportView view) {
        fillSuspendedReport(ctx, view, OeExecType.SUSPENDED, OeOrdStatus.SUSPENDED, ctx.leavesQty());
    }

    /// Fills `view` with the `ExecutionReport` for the cancel of a suspended order (terminal:
    /// nothing remains).
    ///
    /// @param ctx the order's context
    /// @param view the reusable view to fill
    public void fillSuspendedCancel(final MutableOrderContext ctx, final MutableOeExecReportView view) {
        fillSuspendedReport(ctx, view, OeExecType.CANCELLED, OeOrdStatus.CANCELLED, 0L);
        final String origClOrdId = origClOrdIdFor(EXEC_CANCELLED, ctx);
        if (origClOrdId != null) {
            view.origClOrdId(origClOrdId);
        }
    }

    private void fillSuspendedReport(final MutableOrderContext ctx, final MutableOeExecReportView view,
                                     final OeExecType execType, final OeOrdStatus ordStatus,
                                     final long leavesQty) {
        final long cumQty = ctx.cumQty();
        view.reset();
        view.orderId(ctx.orderId());
        view.execId(execIdGenerator.next());
        view.execType(execType);
        view.ordStatus(ordStatus);
        view.clOrdId(ctx.clOrdId());
        fillInstrumentAndOrderShape(view, ctx, leavesQty);
        view.avgPx(cumQty > 0 ? computeAvgPxFixed(ctx) : 0);
    }

    private void fillInstrumentAndOrderShape(final MutableOeExecReportView view,
                                             final MutableOrderContext ctx, final long leavesQty) {
        view.symbol(ctx.symbol());
        view.instrumentReference(referenceOf(ctx.instrumentId()));
        view.side(ctx.side() == 0 ? OeSide.BUY : OeSide.SELL, ctx.side() == 0 ? 1 : 2);
        view.orderDetails(ctx.orderType(), ctx.quantity(), ctx.timeInForce(), clock.getAsLong());
        if (ctx.price() > 0) {
            view.price(ctx.price());
        }
        if (ctx.stopPx() > 0) {
            view.stopPx(ctx.stopPx());
        }
        if (ctx.expireDate() != null) {
            view.expireDate(ctx.expireDate());
        }
        view.cumQty(ctx.cumQty());
        view.leavesQty(leavesQty);
        if (ctx.account() != null && !ctx.account().isEmpty()) {
            view.account(ctx.account());
        }
        view.execInstFlags(ctx.execInst());
        view.peg(ctx.pegType(), ctx.pegOffset(), ctx.pegLimitPrice());
    }

    private static OeExecType oeExecType(final char fixExecType) {
        return switch (fixExecType) {
            case FIX_EXEC_TRADE -> OeExecType.TRADE;
            case FIX_EXEC_CANCELLED -> OeExecType.CANCELLED;
            case FIX_EXEC_REJECTED -> OeExecType.REJECTED;
            case FIX_EXEC_REPLACE -> OeExecType.REPLACED;
            case FIX_EXEC_EXPIRED -> OeExecType.EXPIRED;
            case FIX_EXEC_TRADE_CANCEL -> OeExecType.TRADE_CANCEL;
            case FIX_EXEC_TRADE_CORRECT -> OeExecType.TRADE_CORRECT;
            case FIX_EXEC_SUSPENDED -> OeExecType.SUSPENDED;
            default -> OeExecType.NEW;
        };
    }

    private static OeOrdStatus oeOrdStatus(final char fixOrdStatus) {
        return switch (fixOrdStatus) {
            case FIX_ORDSTATUS_PARTIAL -> OeOrdStatus.PARTIALLY_FILLED;
            case FIX_ORDSTATUS_FILLED -> OeOrdStatus.FILLED;
            case FIX_ORDSTATUS_CANCELLED -> OeOrdStatus.CANCELLED;
            case FIX_ORDSTATUS_REJECTED -> OeOrdStatus.REJECTED;
            case FIX_ORDSTATUS_REPLACED -> OeOrdStatus.REPLACED;
            case FIX_ORDSTATUS_EXPIRED -> OeOrdStatus.EXPIRED;
            case FIX_ORDSTATUS_SUSPENDED -> OeOrdStatus.SUSPENDED;
            default -> OeOrdStatus.NEW;
        };
    }


    /// Builds an `ExecutionReport ExecType=I (OrderStatus)` snapshot
    /// from a live `MutableOrderContext` — the 35=AF (MassStatusRequest)
    /// response path. Matches [ExecutionReportBuilder#buildOrderStatus]:
    /// no mutation, no fill tracking, no duplicate filter.
    ///
    /// @param ctx             the live order context (`leavesQty > 0`)
    /// @param massStatusReqId echoed `MassStatusReqID (584)` from the request
    /// @return the populated encoder
    ExecutionReportEncoder buildOrderStatus(final MutableOrderContext ctx, final String massStatusReqId) {
        final long leavesQty = ctx.leavesQty();
        final long cumQty = ctx.cumQty();

        ExecutionReportEncoder encoder = new ExecutionReportEncoder();
        encoder.orderID(Long.toString(ctx.orderId()));
        encoder.execID(execIdGenerator.next());
        encoder.execType('I');
        encoder.ordStatus(ctx.isSuspended()
                ? FIX_ORDSTATUS_SUSPENDED
                : deriveOrderStatusForStatus(leavesQty, cumQty));
        encoder.clOrdID(ctx.lastAcceptedClOrdId());
        populateInstrumentAndOrderShape(encoder, ctx, leavesQty);
        final long avgPx = cumQty > 0 ? computeAvgPxFixed(ctx) : 0;
        encoder.avgPx(PriceScale.mantissa(avgPx), PriceScale.exponent(avgPx));
        encoder.massStatusReqID(massStatusReqId);
        return encoder;
    }

    /// T-0045 — Builds the `ExecutionReport ExecType=9 (Suspended)`
    /// emitted when an inbound `35=D` carrying `ExecInst='S'` passes
    /// pre-trade validation.
    ///
    /// @param ctx the freshly-stored, suspended order context
    /// @return populated encoder carrying `ExecType=9`
    ExecutionReportEncoder buildSuspended(final MutableOrderContext ctx) {
        return buildSuspendedReport(ctx, FIX_EXEC_SUSPENDED, FIX_ORDSTATUS_SUSPENDED);
    }

    /// T-0045 — Builds the `ExecutionReport ExecType=4 (Cancelled)`
    /// emitted when a participant cancels a suspended order.
    ///
    /// @param ctx the suspended order context being cancelled
    /// @return populated encoder carrying `ExecType=4`
    ExecutionReportEncoder buildSuspendedCancel(final MutableOrderContext ctx) {
        ExecutionReportEncoder encoder = buildSuspendedReport(ctx, FIX_EXEC_CANCELLED, FIX_ORDSTATUS_CANCELLED);
        final String origClOrdId = origClOrdIdFor(EXEC_CANCELLED, ctx);
        if (origClOrdId != null) {
            encoder.origClOrdID(origClOrdId);
        }
        return encoder;
    }

    private ExecutionReportEncoder buildSuspendedReport(final MutableOrderContext ctx,
                                                         final char execType, final char ordStatus) {
        final long leavesQty = ctx.leavesQty();
        final long cumQty = ctx.cumQty();

        ExecutionReportEncoder encoder = new ExecutionReportEncoder();
        encoder.orderID(Long.toString(ctx.orderId()));
        encoder.execID(execIdGenerator.next());
        encoder.execType(execType);
        encoder.ordStatus(ordStatus);
        encoder.clOrdID(ctx.clOrdId());
        // For cancel-of-suspended, LeavesQty is 0 (terminal).
        populateInstrumentAndOrderShape(encoder, ctx,
                execType == FIX_EXEC_CANCELLED ? 0L : leavesQty);
        final long avgPx = cumQty > 0 ? computeAvgPxFixed(ctx) : 0;
        encoder.avgPx(PriceScale.mantissa(avgPx), PriceScale.exponent(avgPx));
        return encoder;
    }

    /// Feature 041: the instrument's reference data, or none if it is unknown.
    private InstrumentReference referenceOf(final int instrumentId) {
        Instrument instrument = instrumentService.findInstrument(instrumentId).orElse(null);
        return instrument != null ? instrument.reference() : InstrumentReference.NONE;
    }

    /// Shared "all the order-shape fields" populator — Symbol, Side,
    /// HandlInst, OrdType, OrderQty, Price, TimeInForce, StopPx,
    /// ExpireDate, TransactTime, CumQty, LeavesQty, Account, ExecInst,
    /// PegOffsetValue.
    private void populateInstrumentAndOrderShape(final ExecutionReportEncoder encoder,
                                                        final MutableOrderContext ctx,
                                                        final long leavesQty) {
        encoder.instrument().symbol(ctx.symbol());
        instrumentFields.reference(encoder.instrument(), referenceOf(ctx.instrumentId()));
        encoder.side(domainSideToFixSide(ctx.side()));
        encoder.handlInst('1');
        encoder.ordType(domainToFixOrdType(ctx.orderType()));
        encoder.orderQtyData().orderQty(ctx.quantity(), 0);
        if (ctx.price() > 0) {
            encoder.price(PriceScale.mantissa(ctx.price()), PriceScale.exponent(ctx.price()));
        }
        encoder.timeInForce((char) ('0' + ctx.timeInForce()));
        if (ctx.stopPx() > 0) {
            encoder.stopPx(PriceScale.mantissa(ctx.stopPx()), PriceScale.exponent(ctx.stopPx()));
        }
        if (ctx.expireDate() != null) {
            encoder.expireDate(ctx.expireDate().getBytes(StandardCharsets.US_ASCII));
        }
        encoder.transactTime(currentUtcTimestamp().getBytes(StandardCharsets.US_ASCII));
        encoder.cumQty(ctx.cumQty(), 0);
        encoder.leavesQty(leavesQty, 0);

        if (ctx.account() != null && !ctx.account().isEmpty()) {
            encoder.account(ctx.account());
        }
        if (ctx.execInst() != ExecInstFlags.NONE) {
            encoder.execInst(ExecInstFlags.toFixString(ctx.execInst()));
        }
        // PegOffsetValue (211) is in the FIX 4.4 dictionary via the
        // PegInstructions component. PegPriceType (1094) and
        // PegLimitPrice (1096) are FIX 5.0 extensions added to our
        // FIX44.xml dialect (T-0129 slice 4c2f) so the venue can echo
        // peg state back to clients — matching QFJ-side behavior.
        if (ctx.pegType() != PegType.NONE.wireValue()) {
            encoder.pegPriceType(toFixPegPriceType(ctx.pegType(), ctx.side()));
            if (ctx.pegOffset() != 0) {
                encoder.pegInstructions().pegOffsetValue(ctx.pegOffset(), 0);
            }
            if (ctx.pegLimitPrice() != 0L) {
                final long cap = ctx.pegLimitPrice();
                encoder.pegLimitPrice(PriceScale.mantissa(cap), PriceScale.exponent(cap));
            }
        }
    }

    /// Derives `OrdStatus` for the 35=AF status snapshot from cumQty
    /// / leavesQty.
    private static char deriveOrderStatusForStatus(final long leavesQty, final long cumQty) {
        if (cumQty == 0) {
            return '0';
        }
        if (leavesQty > 0) {
            return '1';
        }
        return '2';
    }

    /// Maps the market's 0-based `domainSide` (`0=Buy, 1=Sell`) to the
    /// FIX 4.4 `Side (54)` 1-based wire form (`'1'=Buy, '2'=Sell`).
    /// T-0134 — fixes the off-by-one wire encoding that previously
    /// emitted `54=0` (undefined in FIX 4.4) for Buy and `54=1` (Buy)
    /// for Sell.
    private static char domainSideToFixSide(final int domainSide) {
        return domainSide == 0 ? '1' : '2';
    }

    /// Maps domain `PegType` + side to FIX `PegPriceType` (tag 1094).
    /// Mirrors `ExecutionReportBuilder#toFixPegPriceType` so the
    /// Artio-side ER carries the same enum values clients already
    /// validate against.
    private static int toFixPegPriceType(final byte pegType, final int side) {
        return switch (PegType.fromWire(pegType)) {
            case BID_PEG    -> 5;
            case ASK_PEG    -> 4;
            case MID_PEG    -> 2;
            case MARKET_PEG -> side == 0 ? 4 : 5;
            default         -> 0;
        };
    }

    private static char domainToFixOrdType(final int domainType) {
        return switch (domainType) {
            case 1  -> '1'; // Market
            case 4  -> '3'; // Stop
            case 5  -> '4'; // StopLimit
            default -> '2'; // Limit, IOC, FOK
        };
    }

    private static char mapExecType(final int sbeExecType) {
        return switch (sbeExecType) {
            case EXEC_NEW          -> FIX_EXEC_NEW;
            case EXEC_PARTIAL_FILL -> FIX_EXEC_TRADE;
            case EXEC_FILL         -> FIX_EXEC_TRADE;
            case EXEC_CANCELLED    -> FIX_EXEC_CANCELLED;
            case EXEC_REJECTED     -> FIX_EXEC_REJECTED;
            case EXEC_REPLACE      -> FIX_EXEC_REPLACE;
            case EXEC_EXPIRED      -> FIX_EXEC_EXPIRED;
            case EXEC_BUST_CANCEL  -> FIX_EXEC_TRADE_CANCEL;
            case EXEC_BUST_CORRECT -> FIX_EXEC_TRADE_CORRECT;
            default                -> FIX_EXEC_NEW;
        };
    }

    private static char deriveOrdStatus(final int execType, final long leavesQty, final long cumQty) {
        return switch (execType) {
            case EXEC_NEW          -> FIX_ORDSTATUS_NEW;
            case EXEC_PARTIAL_FILL -> FIX_ORDSTATUS_PARTIAL;
            case EXEC_FILL         -> FIX_ORDSTATUS_FILLED;
            case EXEC_CANCELLED    -> FIX_ORDSTATUS_CANCELLED;
            case EXEC_REJECTED     -> FIX_ORDSTATUS_REJECTED;
            case EXEC_REPLACE      -> leavesQty > 0 ? FIX_ORDSTATUS_REPLACED : FIX_ORDSTATUS_FILLED;
            case EXEC_EXPIRED      -> FIX_ORDSTATUS_EXPIRED;
            case EXEC_BUST_CANCEL,
                 EXEC_BUST_CORRECT -> leavesQty > 0 && cumQty > 0
                                      ? FIX_ORDSTATUS_PARTIAL : FIX_ORDSTATUS_NEW;
            default                -> FIX_ORDSTATUS_NEW;
        };
    }

    /// Returns the `OrigClOrdID (41)` a report carries, or `null` for none. A report that
    /// answers a request which renamed the order carries the `ClOrdID` the order had before
    /// that request: a replace confirmation, or (T-0214) the confirmation of a participant's
    /// `OrderCancelRequest`. An unsolicited cancel (expiry, self-match prevention,
    /// cancel-on-disconnect, mass cancel, admin, CINB) answers no request and carries none.
    private static @Nullable String origClOrdIdFor(final int execType, final MutableOrderContext ctx) {
        if (execType == EXEC_REPLACE || (execType == EXEC_CANCELLED && ctx.isCancelRequested())) {
            return ctx.prevClOrdId();
        }
        return null;
    }

    private static long computeAvgPxFixed(final MutableOrderContext ctx) {
        return ctx.averagePrice();
    }

    /// Current wall-clock as FIX UTC timestamp ASCII
    /// (`YYYYMMDD-HH:mm:ss.SSS`). Equivalent to the QFJ-side's
    /// `LocalDateTime.now(ZoneOffset.UTC)` formatting.
    private String currentUtcTimestamp() {
        LocalDateTime ldt = LocalDateTime.ofInstant(Instant.ofEpochMilli(clock.getAsLong()), ZoneOffset.UTC);
        return String.format("%04d%02d%02d-%02d:%02d:%02d.%03d",
                ldt.getYear(), ldt.getMonthValue(), ldt.getDayOfMonth(),
                ldt.getHour(), ldt.getMinute(), ldt.getSecond(),
                ldt.getNano() / 1_000_000);
    }
}
