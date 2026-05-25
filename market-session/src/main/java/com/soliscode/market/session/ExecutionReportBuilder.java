package com.soliscode.market.session;

import java.time.LocalDateTime;
import java.time.ZoneOffset;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.PegType;
import com.soliscode.market.api.features.ExecInstFlags;

import quickfix.Message;
import quickfix.field.Account;
import quickfix.field.AvgPx;
import quickfix.field.ClOrdID;
import quickfix.field.CumQty;
import quickfix.field.ExecID;
import quickfix.field.ExecInst;
import quickfix.field.ExecRefID;
import quickfix.field.ExecType;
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
import quickfix.field.Side;
import quickfix.field.StopPx;
import quickfix.field.Symbol;
import quickfix.field.Text;
import quickfix.field.TimeInForce;
import quickfix.field.TransactTime;

/// Translates `MatchingEvent` into a FIX `ExecutionReport` (MsgType=8).
///
/// Responsibilities:
///
///   - Dedup guard via `DuplicateEventFilter`
///   - Maps SBE ExecType to FIX 4.4 `ExecType` char
///   - Derives `OrdStatus` from `leavesQty` and `execType`
///   - Assigns `ExecID` from `ExecIdGenerator`
///   - Updates `OrderContext` fill tracking (`cumQty`, cumulative notional,
///       `leavesQty`)
///   - Feeds `LastTradePriceCache` on fill events
///   - Records trades in `SessionRateLimitContext.otrMonitor()` on fills
///
///
///
/// Thread safety: session thread (T1) only — no synchronization.
public class ExecutionReportBuilder {

    // SBE ExecType wire values (mirror com.soliscode.market.api.ExecType)
    private static final int EXEC_NEW           = 0;
    private static final int EXEC_PARTIAL_FILL  = 1;
    private static final int EXEC_FILL          = 2;
    private static final int EXEC_CANCELLED     = 3;
    private static final int EXEC_REJECTED      = 4;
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

    // Fixed-point scale for price conversion
    @SuppressWarnings("UnusedVariable") // fixed-point scale, reachable once price conversion lands
    private static final long PRICE_SCALE = 10_000L;

    private final ExecIdGenerator execIdGenerator;
    private final DuplicateEventFilter duplicateEventFilter;
    private final InstrumentService instrumentService;
    private final LastTradePriceCache lastTradePriceCache;

    // Per-session rate-limit context — set by SessionHandler at Logon
    private @Nullable SessionRateLimitContext sessionRateLimitCtx;

    /// Creates a builder wired to the given session-layer components.
    ///
    /// @param execIdGeneratorArg generator for assigning ExecID values
    /// @param duplicateEventFilterArg filter for detecting duplicate events
    /// @param instrumentServiceArg registry for instrument configuration lookups
    /// @param lastTradePriceCacheArg cache for recording last trade prices
    public ExecutionReportBuilder(
            final ExecIdGenerator execIdGeneratorArg,
            final DuplicateEventFilter duplicateEventFilterArg,
            final InstrumentService instrumentServiceArg,
            final LastTradePriceCache lastTradePriceCacheArg) {
        this.execIdGenerator = execIdGeneratorArg;
        this.duplicateEventFilter = duplicateEventFilterArg;
        this.instrumentService = instrumentServiceArg;
        this.lastTradePriceCache = lastTradePriceCacheArg;
    }

    /// Sets the per-session rate-limit context. Called by `SessionHandler` at Logon.
    ///
    /// @param ctx the rate-limit context, or `null` to clear
    public void setSessionRateLimitCtx(final @Nullable SessionRateLimitContext ctx) {
        this.sessionRateLimitCtx = ctx;
    }

    /// Builds a FIX `ExecutionReport` from the given event and order context.
    ///
    /// @param event the matching event
    /// @param ctx the order context; must not be null
    /// @param shardId the matching shard that produced this event
    ///
    /// @return the FIX message, or `null` if the event is a duplicate
    public @Nullable Message build(final MatchingEvent event, final MutableOrderContext ctx, final int shardId) {
        if (!duplicateEventFilter.accept(event, shardId)) {
            // duplicate after matching-layer failover
            return null;
        }

        int execType = event.execType();
        boolean isBustCancel  = execType == EXEC_BUST_CANCEL;
        boolean isBustCorrect = execType == EXEC_BUST_CORRECT;
        boolean isBustOrCorrect = isBustCancel || isBustCorrect;

        // Update fill tracking
        if (event.fillQuantity() > 0) {
            if (isBustCancel) {
                // Reverse the original fill to restore session-layer position
                ctx.reverseFill(event.fillQuantity(), event.fillPrice());
            } else if (!isBustCorrect) {
                ctx.addFill(event.fillQuantity(), event.fillPrice());

                // Feed last trade price cache
                Instrument instCfg =
                        instrumentService.findInstrument(ctx.instrumentId()).orElse(null);
                if (instCfg != null) {
                    lastTradePriceCache.updateClob(instCfg.id(), event.fillPrice());
                }

                // Update OTR monitor
                if (sessionRateLimitCtx != null && sessionRateLimitCtx.otrMonitor() != null) {
                    sessionRateLimitCtx.otrMonitor().recordTrade();
                }
            }
            // BUST_CORRECT: session-layer position adjustment deferred to BustCorrectionCommandHandler
        }

        // Clear pending-replace flag on resolution events (bust/correct do not resolve a pending replace)
        boolean isResolution = execType == EXEC_FILL
                || execType == EXEC_CANCELLED
                || execType == EXEC_REJECTED
                || execType == EXEC_REPLACE
                || execType == EXEC_EXPIRED;
        if (isResolution) {
            ctx.setPendingReplace(false);
        }

        // For bust/correct, leavesQty comes from ctx (post-reversal) since the matching event carries 0
        long leavesQty = isBustOrCorrect ? ctx.leavesQty() : event.leavesQuantity();

        Message er = new Message();
        er.getHeader().setField(new MsgType("8"));
        er.setString(OrderID.FIELD, Long.toString(ctx.orderId()));
        er.setString(ExecID.FIELD, execIdGenerator.next());
        er.setChar(ExecType.FIELD, mapExecType(execType));
        er.setChar(OrdStatus.FIELD, deriveOrdStatus(execType, leavesQty, ctx.cumQty()));
        er.setString(ClOrdID.FIELD, ctx.clOrdId());
        if (execType == EXEC_REPLACE && ctx.prevClOrdId() != null) {
            er.setString(OrigClOrdID.FIELD, ctx.prevClOrdId());
        }
        // ExecRefID (tag 19) carries the fill identity for bust/correct reports
        if (isBustOrCorrect) {
            er.setString(ExecRefID.FIELD, Long.toString(event.fillId()));
        }
        er.setString(Symbol.FIELD, ctx.symbol());
        er.setChar(Side.FIELD, ctx.side() == 0 ? Side.BUY : Side.SELL);
        er.setChar(HandlInst.FIELD, '1');
        er.setChar(OrdType.FIELD, domainToFixOrdType(ctx.orderType()));
        er.setDouble(OrderQty.FIELD, (double) ctx.quantity());
        if (ctx.price() > 0) {
            er.setDouble(Price.FIELD, toDouble(ctx.price()));
        }
        er.setChar(TimeInForce.FIELD, (char) ('0' + ctx.timeInForce()));
        if (ctx.stopPx() > 0) {
            er.setDouble(StopPx.FIELD, toDouble(ctx.stopPx()));
        }
        if (ctx.expireDate() != null) {
            er.setString(ExpireDate.FIELD, ctx.expireDate());
        }
        er.setUtcTimeStamp(TransactTime.FIELD, LocalDateTime.now(ZoneOffset.UTC));
        er.setDouble(CumQty.FIELD, (double) ctx.cumQty());
        er.setDouble(LeavesQty.FIELD, (double) leavesQty);

        if (event.fillQuantity() > 0) {
            er.setDouble(LastPx.FIELD, toDouble(event.fillPrice()));
            er.setDouble(LastQty.FIELD, (double) event.fillQuantity());
            er.setDouble(AvgPx.FIELD, computeAvgPx(ctx));
            // TradeReportID (tag 1003) carries the fill ID for bust/correction lookup
            if (!isBustOrCorrect && event.fillId() != 0) {
                er.setString(1003, Long.toString(event.fillId()));
            }
        } else {
            er.setDouble(AvgPx.FIELD, 0.0);
        }

        if (ctx.account()
                != null && !ctx.account().isEmpty()) {
            er.setString(Account.FIELD, ctx.account());
        }

        // Feature 025: echo peg tags back to the client
        if (ctx.pegType() != PegType.NONE.wireValue()) {
            er.setString(1094, String.valueOf(toFixPegPriceType(ctx.pegType(), ctx.side())));
            if (ctx.pegOffset() != 0) {
                er.setString(211, String.valueOf(ctx.pegOffset()));
            }
            if (ctx.pegLimitPrice() != 0L) {
                er.setDouble(1096, toDouble(ctx.pegLimitPrice()));
            }
        }

        // T-0028: echo ExecInst (tag 18) parsed flags back to the client
        if (ctx.execInst() != ExecInstFlags.NONE) {
            er.setString(ExecInst.FIELD, ExecInstFlags.toFixString(ctx.execInst()));
        }

        // T-0046: stamp the session-originated cancel text (e.g.
        // "CINB: no longer at best") on the terminal ER ExecType=4.
        // Cleared after emission so a duplicate event for the same
        // orderId (filtered out earlier by `duplicateEventFilter` in
        // practice) cannot publish a second copy.
        if (execType == EXEC_CANCELLED && ctx.cancelText() != null) {
            er.setString(Text.FIELD, ctx.cancelText());
            ctx.setCancelText(null);
        }

        return er;
    }

    /// Builds an `ExecutionReport (35=8)` `ExecType=I (OrderStatus)`
    /// snapshot from a live `MutableOrderContext`. Used by
    /// `SessionHandler.handleMassStatusRequest` to stream one report
    /// per open order in response to `OrderMassStatusRequest (35=AF)`.
    ///
    /// **No mutation, no fill tracking, no duplicate filter.** This
    /// path is a pure read of session-side state — it never touches
    /// `cumQty`, `lastTradePriceCache`, the OTR monitor, or the
    /// `DuplicateEventFilter`. Operationally that means the same
    /// context can be streamed any number of times without risk of
    /// double-counting fills or producing stale events.
    ///
    /// Field set mirrors the existing [#build] path for new and
    /// resting orders, with these differences:
    ///
    /// - `ExecType` is always `'I' (OrderStatus)`.
    /// - `OrdStatus` is derived from `cumQty` and `leavesQty`:
    ///   `0 (New)` for never-filled, `1 (PartiallyFilled)` for partial,
    ///   else `2 (Filled)` (impossible here in practice — caller
    ///   filters by `leavesQty > 0`).
    /// - `LastPx` / `LastQty` / fill-related fields are never set.
    /// - `MassStatusReqID` (tag 584) is set from `massStatusReqId` so
    ///   the requester can correlate the stream back to its request.
    ///
    /// @param ctx              the live order context (caller verified `leavesQty > 0`)
    /// @param massStatusReqId  echoed `MassStatusReqID (584)` from the inbound 35=AF
    /// @return the `ExecutionReport (35=8)` snapshot message
    public Message buildOrderStatus(final MutableOrderContext ctx, final String massStatusReqId) {
        long leavesQty = ctx.leavesQty();
        long cumQty = ctx.cumQty();

        Message er = new Message();
        er.getHeader().setField(new MsgType("8"));
        er.setString(OrderID.FIELD, Long.toString(ctx.orderId()));
        er.setString(ExecID.FIELD, execIdGenerator.next());
        er.setChar(ExecType.FIELD, 'I');
        // T-0045: suspended orders are reported with `OrdStatus=9
        // (Suspended)` in the status stream regardless of their
        // (always-empty) fill state.
        er.setChar(OrdStatus.FIELD, ctx.isSuspended()
                ? FIX_ORDSTATUS_SUSPENDED
                : deriveOrderStatusForStatus(leavesQty, cumQty));
        er.setString(ClOrdID.FIELD, ctx.clOrdId());
        er.setString(Symbol.FIELD, ctx.symbol());
        er.setChar(Side.FIELD, ctx.side() == 0 ? Side.BUY : Side.SELL);
        er.setChar(HandlInst.FIELD, '1');
        er.setChar(OrdType.FIELD, domainToFixOrdType(ctx.orderType()));
        er.setDouble(OrderQty.FIELD, (double) ctx.quantity());
        if (ctx.price() > 0) {
            er.setDouble(Price.FIELD, toDouble(ctx.price()));
        }
        er.setChar(TimeInForce.FIELD, (char) ('0' + ctx.timeInForce()));
        if (ctx.stopPx() > 0) {
            er.setDouble(StopPx.FIELD, toDouble(ctx.stopPx()));
        }
        if (ctx.expireDate() != null) {
            er.setString(ExpireDate.FIELD, ctx.expireDate());
        }
        er.setUtcTimeStamp(TransactTime.FIELD, LocalDateTime.now(ZoneOffset.UTC));
        er.setDouble(CumQty.FIELD, (double) cumQty);
        er.setDouble(LeavesQty.FIELD, (double) leavesQty);
        er.setDouble(AvgPx.FIELD, cumQty > 0 ? computeAvgPx(ctx) : 0.0);
        if (ctx.account() != null && !ctx.account().isEmpty()) {
            er.setString(Account.FIELD, ctx.account());
        }
        if (ctx.pegType() != PegType.NONE.wireValue()) {
            er.setString(1094, String.valueOf(toFixPegPriceType(ctx.pegType(), ctx.side())));
            if (ctx.pegOffset() != 0) {
                er.setString(211, String.valueOf(ctx.pegOffset()));
            }
            if (ctx.pegLimitPrice() != 0L) {
                er.setDouble(1096, toDouble(ctx.pegLimitPrice()));
            }
        }
        // T-0028: echo ExecInst (tag 18) parsed flags back to the client
        if (ctx.execInst() != ExecInstFlags.NONE) {
            er.setString(ExecInst.FIELD, ExecInstFlags.toFixString(ctx.execInst()));
        }
        // MassStatusReqID (tag 584) — required on each ER in the stream
        // so the client can correlate.
        er.setString(584, massStatusReqId);
        return er;
    }

    /// T-0045 — Builds the `ExecutionReport ExecType=9 (Suspended)`
    /// emitted when an inbound `35=D` carrying `ExecInst='S'` passes
    /// pre-trade validation. The order context is already stored in
    /// [OrderContextStore]; this method does not mutate `cumQty`,
    /// `lastTradePriceCache`, or the OTR monitor — the order never
    /// reaches the matching layer and never trades.
    ///
    /// Field set mirrors [#buildOrderStatus] minus the `MassStatusReqID`
    /// (584), with `ExecType='9'` and `OrdStatus='9'`. `LeavesQty`
    /// reports the full order quantity and `CumQty` is zero (a freshly
    /// suspended order has never traded).
    ///
    /// @param ctx the freshly-stored, suspended order context
    /// @return the `ExecutionReport (35=8)` carrying `ExecType=9`
    public Message buildSuspended(final MutableOrderContext ctx) {
        return buildSuspendedReport(ctx, FIX_EXEC_SUSPENDED, FIX_ORDSTATUS_SUSPENDED);
    }

    /// T-0045 — Builds the `ExecutionReport ExecType=4 (Cancelled)`
    /// emitted when a participant cancels a suspended order. Same shape
    /// as [#buildSuspended] but with `ExecType='4'` and
    /// `OrdStatus='4' (Cancelled)` since the order is now terminal.
    /// The caller (`SessionHandler.handleCancelRequest`) is responsible
    /// for removing the context from [OrderContextStore] after emission.
    ///
    /// @param ctx the suspended order context being cancelled
    /// @return the `ExecutionReport (35=8)` carrying `ExecType=4`
    public Message buildSuspendedCancel(final MutableOrderContext ctx) {
        return buildSuspendedReport(ctx, FIX_EXEC_CANCELLED, FIX_ORDSTATUS_CANCELLED);
    }

    /// Shared body for the two T-0045 builders. Same field set as
    /// [#buildOrderStatus] minus `MassStatusReqID` (584) — suspended
    /// reports flow on the participant's session-event stream, not in
    /// response to a `35=AF`.
    private Message buildSuspendedReport(final MutableOrderContext ctx,
                                          final char execType, final char ordStatus) {
        long leavesQty = ctx.leavesQty();
        long cumQty = ctx.cumQty();

        Message er = new Message();
        er.getHeader().setField(new MsgType("8"));
        er.setString(OrderID.FIELD, Long.toString(ctx.orderId()));
        er.setString(ExecID.FIELD, execIdGenerator.next());
        er.setChar(ExecType.FIELD, execType);
        er.setChar(OrdStatus.FIELD, ordStatus);
        er.setString(ClOrdID.FIELD, ctx.clOrdId());
        er.setString(Symbol.FIELD, ctx.symbol());
        er.setChar(Side.FIELD, ctx.side() == 0 ? Side.BUY : Side.SELL);
        er.setChar(HandlInst.FIELD, '1');
        er.setChar(OrdType.FIELD, domainToFixOrdType(ctx.orderType()));
        er.setDouble(OrderQty.FIELD, (double) ctx.quantity());
        if (ctx.price() > 0) {
            er.setDouble(Price.FIELD, toDouble(ctx.price()));
        }
        er.setChar(TimeInForce.FIELD, (char) ('0' + ctx.timeInForce()));
        if (ctx.stopPx() > 0) {
            er.setDouble(StopPx.FIELD, toDouble(ctx.stopPx()));
        }
        if (ctx.expireDate() != null) {
            er.setString(ExpireDate.FIELD, ctx.expireDate());
        }
        er.setUtcTimeStamp(TransactTime.FIELD, LocalDateTime.now(ZoneOffset.UTC));
        er.setDouble(CumQty.FIELD, (double) cumQty);
        er.setDouble(LeavesQty.FIELD,
                (double) (execType == FIX_EXEC_CANCELLED ? 0L : leavesQty));
        er.setDouble(AvgPx.FIELD, cumQty > 0 ? computeAvgPx(ctx) : 0.0);
        if (ctx.account() != null && !ctx.account().isEmpty()) {
            er.setString(Account.FIELD, ctx.account());
        }
        if (ctx.pegType() != PegType.NONE.wireValue()) {
            er.setString(1094, String.valueOf(toFixPegPriceType(ctx.pegType(), ctx.side())));
            if (ctx.pegOffset() != 0) {
                er.setString(211, String.valueOf(ctx.pegOffset()));
            }
            if (ctx.pegLimitPrice() != 0L) {
                er.setDouble(1096, toDouble(ctx.pegLimitPrice()));
            }
        }
        // T-0028: echo ExecInst (tag 18) parsed flags back to the client
        if (ctx.execInst() != ExecInstFlags.NONE) {
            er.setString(ExecInst.FIELD, ExecInstFlags.toFixString(ctx.execInst()));
        }
        return er;
    }

    /// Derives `OrdStatus` for a status snapshot from cumQty / leavesQty.
    private static char deriveOrderStatusForStatus(final long leavesQty, final long cumQty) {
        if (cumQty == 0) {
            return '0'; // New
        }
        if (leavesQty > 0) {
            return '1'; // PartiallyFilled
        }
        return '2'; // Filled (caller should have filtered out terminal orders, but be safe)
    }

    // --- private helpers ---

    private static char domainToFixOrdType(final int domainType) {
        return switch (domainType) {
            case 1  -> '1'; // Market
            case 4  -> '3'; // Stop
            case 5  -> '4'; // StopLimit
            default -> '2'; // Limit, IOC, FOK
        };
    }

    private char mapExecType(final int sbeExecType) {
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

    private char deriveOrdStatus(final int execType, final long leavesQty, final long cumQty) {
        return switch (execType) {
            case EXEC_NEW          -> FIX_ORDSTATUS_NEW;
            case EXEC_PARTIAL_FILL -> FIX_ORDSTATUS_PARTIAL;
            case EXEC_FILL         -> FIX_ORDSTATUS_FILLED;
            case EXEC_CANCELLED    -> FIX_ORDSTATUS_CANCELLED;
            case EXEC_REJECTED     -> FIX_ORDSTATUS_REJECTED;
            case EXEC_REPLACE      -> leavesQty > 0 ? FIX_ORDSTATUS_REPLACED : FIX_ORDSTATUS_FILLED;
            case EXEC_EXPIRED      -> FIX_ORDSTATUS_EXPIRED;
            // leavesQty and cumQty come from ctx after reverseFill() for bust/correct events.
            // cumQty == 0 means all fills were reversed → order is back to New.
            // cumQty > 0 means partial fills remain → PartiallyFilled.
            case EXEC_BUST_CANCEL,
                 EXEC_BUST_CORRECT -> leavesQty > 0 && cumQty > 0
                                      ? FIX_ORDSTATUS_PARTIAL : FIX_ORDSTATUS_NEW;
            default                -> FIX_ORDSTATUS_NEW;
        };
    }

    private double computeAvgPx(final MutableOrderContext ctx) {
        if (ctx.cumQty()
                == 0) {
            return 0.0;
        }
        long avgPxFixed = ctx.cumNotional() / ctx.cumQty();
        return toDouble(avgPxFixed);
    }

    private static double toDouble(final long fixedPrice) {
        return fixedPrice / 10_000.0;
    }

    // Maps domain PegType + side to FIX PegPriceType (tag 1094).
    // MARKET_PEG buy→BestOffer(4), sell→BestBid(5); BID_PEG→5, ASK_PEG→4, MID_PEG→2.
    private static int toFixPegPriceType(final byte pegType, final int side) {
        return switch (PegType.fromWire(pegType)) {
            case BID_PEG    -> 5;
            case ASK_PEG    -> 4;
            case MID_PEG    -> 2;
            case MARKET_PEG -> side == 0 ? 4 : 5;
            default         -> 0;
        };
    }
}
