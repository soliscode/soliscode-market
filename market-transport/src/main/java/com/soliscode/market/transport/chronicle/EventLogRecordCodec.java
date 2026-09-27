package com.soliscode.market.transport.chronicle;

import net.openhft.chronicle.bytes.Bytes;

import com.soliscode.market.transport.inprocess.MutableMatchingEvent;

/// Decoder for the event-log entries written by `EventLogWriter`
/// (`market-matching`). The layout is owned by that writer; this class is the
/// single read-side copy of it, shared by the Topology B session catch-up
/// tailer ([ChronicleEventLogTailer]) and `market-event-feed-core` (ADR-037).
///
/// Entry layout (raw Chronicle `Bytes`, in order):
///
/// | Field | Type |
/// |-------|------|
/// | eventType | int |
/// | orderId | long |
/// | execType | int |
/// | fillPrice | long |
/// | fillQuantity | long |
/// | leavesQuantity | long |
/// | cumulativeQuantity | long |
/// | eventSeqNo | long |
/// | receiptTimestampNs | long |
/// | executionTimestampNs | long |
/// | clOrdId | UTF-8 string |
///
/// `PHASE_CHANGE` events reuse the envelope: `orderId` carries the
/// instrumentId, `execType` the `TradingState` wire value, `fillPrice` the
/// `AuctionSubPhase` wire value and `fillQuantity` the auction uncross
/// deadline (see `InstrumentProcessor.emitPhaseChange`).
///
/// Thread safety: stateless; safe from any thread.
public final class EventLogRecordCodec {

    private EventLogRecordCodec() {
    }

    /// Decodes the fixed-width fields of one entry into `into`, leaving
    /// `clOrdId` unread. Does not allocate.
    ///
    /// @param bytes the entry bytes, positioned at the start of the entry
    /// @param into the reusable event to populate (reset first)
    /// @return `false` if the entry is empty, `true` once decoded
    public static boolean decode(final Bytes<?> bytes, final MutableMatchingEvent into) {
        if (bytes.readRemaining() == 0) {
            return false;
        }
        into.reset();
        into.eventType(bytes.readInt());
        into.orderId(bytes.readLong());
        into.execType(bytes.readInt());
        into.fillPrice(bytes.readLong());
        into.fillQuantity(bytes.readLong());
        into.leavesQuantity(bytes.readLong());
        into.cumulativeQuantity(bytes.readLong());
        into.eventSeqNo(bytes.readLong());
        into.receiptTimestampNs(bytes.readLong());
        into.executionTimestampNs(bytes.readLong());
        return true;
    }

    /// Decodes an entry including the trailing `clOrdId`. Allocates the
    /// `clOrdId` string; use [#decode] on allocation-sensitive paths.
    ///
    /// @param bytes the entry bytes, positioned at the start of the entry
    /// @param into the reusable event to populate (reset first)
    /// @return `false` if the entry is empty, `true` once decoded
    public static boolean decodeWithClOrdId(final Bytes<?> bytes, final MutableMatchingEvent into) {
        if (!decode(bytes, into)) {
            return false;
        }
        if (bytes.readRemaining() > 0) {
            String clOrdId = bytes.readUtf8();
            into.clOrdId(clOrdId == null ? "" : clOrdId);
        }
        return true;
    }
}
