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
/// The venue-state events (T-0190) reuse the envelope:
///
/// - `PHASE_CHANGE`: `orderId` = instrumentId, `execType` = `TradingState` wire value,
///   `fillPrice` = `AuctionSubPhase` wire value, `fillQuantity` = auction uncross deadline,
///   `leavesQuantity` = admin transition token (0 if none).
/// - `PRICE_REFERENCE`: `orderId` = instrumentId, `execType` = source (1 = with a phase change,
///   the last trade price; 2 = auction uncross), `fillPrice` = reference price.
/// - `KILL_SWITCH_ACK`: `orderId` = target id, `execType` = `KillSwitchScope` wire value
///   (1 session, 2 firm, 3 account), `fillPrice` = 1 blocked / 0 released,
///   `leavesQuantity` = the command's sequence number.
///
/// The matching recovery fence has `eventType` −1. Readers of order events skip all of these
/// (`EventType.isExecutionReport`). See `InstrumentProcessor` for the emission points.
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
