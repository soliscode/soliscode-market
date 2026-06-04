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
