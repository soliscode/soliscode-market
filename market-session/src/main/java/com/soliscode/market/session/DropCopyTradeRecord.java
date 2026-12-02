/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.jspecify.annotations.Nullable;

/// Immutable snapshot of a paired trade, queued for delivery to drop
/// copy sessions.
///
/// `TradePairingCoordinator` constructs one of these on the second leg
/// of a fill pair and offers it to all matching `DropCopySessionState`
/// queues via `DropCopyDispatcher.fanOut`. The consumer thread
/// (`DropCopyConsumerThread`) reads it back and builds a FIX
/// `TradeCaptureReport` for the Artio session via
/// [ArtioTradeCaptureReportBuilder].
///
/// T-0129 slice 4c2g — replaces the QFJ-side path where the dispatcher
/// queued pre-built `QuickFIX/J Message` instances. The Artio-side
/// `Session.trySend(Encoder)` API requires building the encoder on the
/// consumer thread (Artio encoders carry their own backing buffer and
/// are not safe to publish across threads).
///
/// @param transType       trade-report transaction type (FIX TradeReportTransType)
/// @param lastPrice       fill price in fixed-point ticks
/// @param lastQuantity    fill quantity
/// @param transactTimeMs  trade execution time, epoch milliseconds
/// @param aggressorFirmId firm id of the aggressing (taker) side
/// @param passiveFirmId   firm id of the passive (maker) side
/// @param symbol          instrument symbol
/// @param aggressorSide   per-side snapshot for the aggressing order
/// @param passiveSide     per-side snapshot for the passive order
/// @param mechanism       T-0307: [#ORDER_BOOK] or [#RFQ], for TrdSubType (829)
/// @param matchId         T-0307: the id both sides share, TrdMatchID (880): the order-book fill id or
///                        the RFQ trade id; 0 for none (an auction fill), and 880 is left off
/// @param secondaryExecId T-0307: an RFQ trade's id, SecondaryExecID (527), as both its
///                        ExecutionReports carry it; 0 for none
/// @param anonymous       T-0313 (RQ-13): an RFQ trade under the `ANONYMOUS` disclosure model; each firm's
///                        copy leaves out the other side's Account and ClOrdID
/// @param matchIncarnation T-0511: the log incarnation of an order-book trade of the matching cluster: its
///                        id is this and `matchId` together, written as one text in TrdMatchID. 0 for none
public record DropCopyTradeRecord(
        int transType,
        long lastPrice,
        long lastQuantity,
        long transactTimeMs,
        int aggressorFirmId,
        int passiveFirmId,
        String symbol,
        DropCopySideSnapshot aggressorSide,
        DropCopySideSnapshot passiveSide,
        int mechanism,
        long matchId,
        long secondaryExecId,
        boolean anonymous,
        long matchIncarnation) {

    /// T-0307: an order-book trade.
    public static final int ORDER_BOOK = 0;
    /// T-0307: an RFQ trade.
    public static final int RFQ = 1;

    /// An order-book trade with no match id (as before T-0307).
    ///
    /// @param transTypeArg       trade-report transaction type
    /// @param lastPriceArg       fill price
    /// @param lastQuantityArg    fill quantity
    /// @param transactTimeMsArg  trade time, epoch milliseconds
    /// @param aggressorFirmIdArg the aggressor's firm
    /// @param passiveFirmIdArg   the passive side's firm
    /// @param symbolArg          instrument symbol
    /// @param aggressorSideArg   the aggressor's side
    /// @param passiveSideArg     the passive side
    public DropCopyTradeRecord(final int transTypeArg, final long lastPriceArg, final long lastQuantityArg,
            final long transactTimeMsArg, final int aggressorFirmIdArg, final int passiveFirmIdArg,
            final String symbolArg, final DropCopySideSnapshot aggressorSideArg,
            final DropCopySideSnapshot passiveSideArg) {
        this(transTypeArg, lastPriceArg, lastQuantityArg, transactTimeMsArg, aggressorFirmIdArg, passiveFirmIdArg,
                symbolArg, aggressorSideArg, passiveSideArg, ORDER_BOOK, 0L, 0L, false);
    }

    /// A trade whose copies name both sides (as before T-0313).
    ///
    /// @param transTypeArg       trade-report transaction type
    /// @param lastPriceArg       fill price
    /// @param lastQuantityArg    fill quantity
    /// @param transactTimeMsArg  trade time, epoch milliseconds
    /// @param aggressorFirmIdArg the aggressor's firm
    /// @param passiveFirmIdArg   the passive side's firm
    /// @param symbolArg          instrument symbol
    /// @param aggressorSideArg   the aggressor's side
    /// @param passiveSideArg     the passive side
    /// @param mechanismArg       [#ORDER_BOOK] or [#RFQ]
    /// @param matchIdArg         TrdMatchID, 0 for none
    /// @param secondaryExecIdArg SecondaryExecID, 0 for none
    public DropCopyTradeRecord(final int transTypeArg, final long lastPriceArg, final long lastQuantityArg,
            final long transactTimeMsArg, final int aggressorFirmIdArg, final int passiveFirmIdArg,
            final String symbolArg, final DropCopySideSnapshot aggressorSideArg,
            final DropCopySideSnapshot passiveSideArg, final int mechanismArg, final long matchIdArg,
            final long secondaryExecIdArg) {
        this(transTypeArg, lastPriceArg, lastQuantityArg, transactTimeMsArg, aggressorFirmIdArg, passiveFirmIdArg,
                symbolArg, aggressorSideArg, passiveSideArg, mechanismArg, matchIdArg, secondaryExecIdArg, false, 0L);
    }

    /// A trade with no log incarnation: its `matchId` is its whole id.
    ///
    /// @param transTypeArg       TradeReportTransType
    /// @param lastPriceArg       the trade's price
    /// @param lastQuantityArg    the trade's quantity
    /// @param transactTimeMsArg  the trade's time
    /// @param aggressorFirmIdArg the aggressor's firm
    /// @param passiveFirmIdArg   the passive side's firm
    /// @param symbolArg          instrument symbol
    /// @param aggressorSideArg   the aggressor's side
    /// @param passiveSideArg     the passive side
    /// @param mechanismArg       [#ORDER_BOOK] or [#RFQ]
    /// @param matchIdArg         TrdMatchID, 0 for none
    /// @param secondaryExecIdArg SecondaryExecID, 0 for none
    /// @param anonymousArg       whether the copy leaves out the other side's Account and ClOrdID
    public DropCopyTradeRecord(final int transTypeArg, final long lastPriceArg, final long lastQuantityArg,
            final long transactTimeMsArg, final int aggressorFirmIdArg, final int passiveFirmIdArg,
            final String symbolArg, final DropCopySideSnapshot aggressorSideArg,
            final DropCopySideSnapshot passiveSideArg, final int mechanismArg, final long matchIdArg,
            final long secondaryExecIdArg, final boolean anonymousArg) {
        this(transTypeArg, lastPriceArg, lastQuantityArg, transactTimeMsArg, aggressorFirmIdArg, passiveFirmIdArg,
                symbolArg, aggressorSideArg, passiveSideArg, mechanismArg, matchIdArg, secondaryExecIdArg,
                anonymousArg, 0L);
    }

    /// Per-side snapshot of order context + fill, for the
    /// `NoSides` repeating group on `TradeCaptureReport`.
    ///
    /// @param side          order side wire value (buy/sell)
    /// @param orderId       server-assigned order id
    /// @param clOrdId       client order id, or null if unavailable
    /// @param cumQty        cumulative filled quantity for this side
    /// @param leavesQty     remaining open quantity for this side
    /// @param account       order account, or null if unavailable
    /// @param execInstFlags packed ExecInst flag bits for this side
    /// @param ordStatus     FIX OrdStatus char for this side
    /// @param orderIdText   T-0307: the OrderID (37) as text when it is not a number (an RFQ side's,
    ///                      `R<n>-1`); `null` to print [#orderId]
    public record DropCopySideSnapshot(
            int side,
            long orderId,
            @Nullable String clOrdId,
            long cumQty,
            long leavesQty,
            @Nullable String account,
            int execInstFlags,
            char ordStatus,
            @Nullable String orderIdText) {

        /// A side whose OrderID is a number (an order-book order).
        ///
        /// @param sideArg          order side wire value
        /// @param orderIdArg       server-assigned order id
        /// @param clOrdIdArg       client order id, or null
        /// @param cumQtyArg        cumulative filled quantity
        /// @param leavesQtyArg     remaining open quantity
        /// @param accountArg       order account, or null
        /// @param execInstFlagsArg packed ExecInst flag bits
        /// @param ordStatusArg     FIX OrdStatus char
        public DropCopySideSnapshot(final int sideArg, final long orderIdArg, final @Nullable String clOrdIdArg,
                final long cumQtyArg, final long leavesQtyArg, final @Nullable String accountArg,
                final int execInstFlagsArg, final char ordStatusArg) {
            this(sideArg, orderIdArg, clOrdIdArg, cumQtyArg, leavesQtyArg, accountArg, execInstFlagsArg,
                    ordStatusArg, null);
        }
    }
}
