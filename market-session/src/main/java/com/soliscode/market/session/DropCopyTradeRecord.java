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
public record DropCopyTradeRecord(
        int transType,
        long lastPrice,
        long lastQuantity,
        long transactTimeMs,
        int aggressorFirmId,
        int passiveFirmId,
        String symbol,
        DropCopySideSnapshot aggressorSide,
        DropCopySideSnapshot passiveSide) {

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
    public record DropCopySideSnapshot(
            int side,
            long orderId,
            @Nullable String clOrdId,
            long cumQty,
            long leavesQty,
            @Nullable String account,
            int execInstFlags,
            char ordStatus) { }
}
