/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.chronicle;

import net.openhft.chronicle.bytes.Bytes;

import com.soliscode.market.api.MatchingEvent;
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
/// | clOrdId | UTF-8 string (stop-bit length + bytes) |
/// | fillId | long — T-0209; absent in entries written before it (read as 0) |
/// | refusedCommandType, refusalReason | 2 bytes — T-0219; absent in entries written before it (read as 0) |
/// | instrumentId, accountId, side | int, int, byte — T-0271: the order's, on executions; absent before (0) |
/// | replaceFill | byte — T-0387: 1 for a fill made by the cancel/replace being applied; absent before (0) |
/// | commandSeqNo, commandIndex | long, int — T-0404: the writing command, the entry's index in it (0, -1: none) |
/// | firmId, execInstFlags | int, byte — T-0606: a fill's order's firm and `ExecInst` flags; absent before (0) |
///
/// The venue-state events (T-0190) reuse the envelope:
///
/// - `PHASE_CHANGE`: `orderId` = instrumentId, `execType` = `TradingState` wire value,
///   `fillPrice` = `AuctionSubPhase` wire value, `fillQuantity` = auction uncross deadline,
///   `leavesQuantity` = admin transition token (0 if none), `cumulativeQuantity` = 1 when it
///   announces an instrument held halted at the end of its trading day (T-0250), otherwise 0.
/// - `PRICE_REFERENCE`: `orderId` = instrumentId, `execType` = source (1 = with a phase change,
///   the last trade price; 2 = auction uncross), `fillPrice` = reference price.
/// - `KILL_SWITCH_ACK`: `orderId` = target id, `execType` = `KillSwitchScope` wire value
///   (1 session, 2 firm, 3 account), `fillPrice` = 1 blocked / 0 released,
///   `leavesQuantity` = the command's sequence number.
/// - `EOD_CUT` (T-0247): `orderId` = 0, `fillPrice` = the business date (`yyyymmdd`),
///   `eventSeqNo` and `leavesQuantity` = the `EOD_CUT` command's sequence number. Emitted by
///   `MatchingInstruments`.
///
/// T-0404's two fields are read by matching's recovery only (`EventLogWriter.scanTail`), not here.
/// The matching recovery fence has `eventType` −1 (T-0404: in the full layout, its ClOrdID the marker
/// `RECOVERY_FENCE`, its command the last one recovery applied). Readers of order events skip all of these
/// (`EventType.isExecutionReport`). See `InstrumentProcessor` for the emission points.
///
/// Thread safety: stateless; safe from any thread.
public final class EventLogRecordCodec {

    private EventLogRecordCodec() {
    }

    /// Decodes one entry into `into`, its `clOrdId` as bytes (T-0606: a fill's, for drop copy). Does not allocate.
    ///
    /// @param bytes the entry bytes, positioned at the start of the entry
    /// @param into the reusable event to populate (reset first)
    /// @return `false` if the entry is empty, `true` once decoded
    public static boolean decode(final Bytes<?> bytes, final MutableMatchingEvent into) {
        if (!decodeFixed(bytes, into)) {
            return false;
        }
        if (bytes.readRemaining() > 0) {
            long clOrdIdLength = bytes.readStopBit();
            int kept = (int) Math.min(clOrdIdLength, MatchingEvent.CL_ORD_ID_BYTES);
            for (int i = 0; i < kept; i++) {
                into.clOrdIdByte(i, bytes.readByte());
            }
            into.clOrdIdLength(kept);
            if (clOrdIdLength > kept) {
                bytes.readSkip(clOrdIdLength - kept);
            }
        }
        readFillId(bytes, into);
        return true;
    }

    /// Decodes an entry including the trailing `clOrdId`. Allocates the
    /// `clOrdId` string; use [#decode] on allocation-sensitive paths.
    ///
    /// @param bytes the entry bytes, positioned at the start of the entry
    /// @param into the reusable event to populate (reset first)
    /// @return `false` if the entry is empty, `true` once decoded
    public static boolean decodeWithClOrdId(final Bytes<?> bytes, final MutableMatchingEvent into) {
        if (!decodeFixed(bytes, into)) {
            return false;
        }
        if (bytes.readRemaining() > 0) {
            String clOrdId = bytes.readUtf8();
            into.clOrdId(clOrdId == null ? "" : clOrdId);
        }
        readFillId(bytes, into);
        return true;
    }

    /// T-0209: the trailing fill id, when the entry has one.
    private static void readFillId(final Bytes<?> bytes, final MutableMatchingEvent into) {
        if (bytes.readRemaining() >= Long.BYTES) {
            into.fillId(bytes.readLong());
        }
        // T-0219: the refusal marker follows the fill id, when the entry has one.
        if (bytes.readRemaining() >= 2) {
            int commandType = bytes.readUnsignedByte();
            int reason = bytes.readUnsignedByte();
            into.refusal(commandType, reason);
        }
        // T-0271: the order's instrument, account and side follow, when the entry has them.
        if (bytes.readRemaining() >= 9) {
            int instrumentId = bytes.readInt();
            int accountId = bytes.readInt();
            int side = bytes.readUnsignedByte();
            into.attribution(instrumentId, side, accountId);
        }
        // T-0387: whether a fill was made by the cancel/replace being applied, when the entry says.
        if (bytes.readRemaining() >= 1) {
            into.replaceFill(bytes.readUnsignedByte() == 1);
        }
        // T-0606: past T-0404's command fields (matching's recovery reads them), a fill's firm and flags.
        if (bytes.readRemaining() >= Long.BYTES + Integer.BYTES + Integer.BYTES + 1) {
            bytes.readSkip(Long.BYTES + Integer.BYTES);
            int firmId = bytes.readInt();
            into.order(firmId, bytes.readUnsignedByte());
        }
    }

    private static boolean decodeFixed(final Bytes<?> bytes, final MutableMatchingEvent into) {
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
}
