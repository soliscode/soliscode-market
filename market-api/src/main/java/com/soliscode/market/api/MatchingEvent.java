/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import org.jspecify.annotations.Nullable;

/// An event from the matching layer to the session layer.
///
/// Contains order lifecycle results: fills, acknowledgements, rejections.
/// Implementations may be flyweights backed by a buffer (valid only until
/// the buffer is reused) or standalone POJOs.
public interface MatchingEvent {

    /// T-0250 (Feature 016 Rule PH-9) — the `cumulativeQuantity` of a `PHASE_CHANGE` that announces
    /// an instrument held `HALTED` or `SUSPENDED` at the end of its trading day: its day is closed
    /// out as if it had closed (Day orders, good-till-date orders due before the next open, the
    /// venue's end of day), but it stays halted. Every other `PHASE_CHANGE` carries 0.
    long PHASE_CHANGE_TRADING_DAY_ENDED = 1L;

    /// T-0606 (ADR 064): the longest `ClOrdID` an event carries, in bytes (the record's slot).
    int CL_ORD_ID_BYTES = 64;

    /// Event type discriminator (1=ExecReport, 2=BookChanged, 3=PriceReference, etc.).
    ///
    /// @return the event type wire value
    int eventType();

    /// The order identity this event refers to.
    ///
    /// @return the order ID
    long orderId();

    /// Execution type (0=New, 1=PartialFill, 2=Fill, 3=Cancelled, 4=Rejected, 5=Replace, 6=Expired).
    ///
    /// @return the exec type wire value
    int execType();

    /// Fill price; fixed-point x 10,000; 0 for non-fill events.
    ///
    /// @return the fill price
    long fillPrice();

    /// Fill quantity; 0 for non-fill events.
    ///
    /// @return the fill quantity
    long fillQuantity();

    /// Remaining unfilled quantity after this event.
    ///
    /// @return the leaves quantity
    long leavesQuantity();

    /// Cumulative filled quantity including this event.
    ///
    /// @return the cumulative quantity
    long cumulativeQuantity();

    /// Monotonically increasing event sequence number assigned by EventLogWriter.
    /// Used by DuplicateEventFilter to discard duplicates after failover.
    /// 0 in Topology A (no event log).
    ///
    /// @return the event sequence number, or 0
    long eventSeqNo();

    /// Nanosecond receipt timestamp from the original `MatchingCommand` (Feature 028).
    ///
    /// @return the receipt timestamp in nanoseconds
    long receiptTimestampNs();

    /// Nanosecond execution timestamp assigned by InstrumentProcessor (Feature 028).
    ///
    /// @return the execution timestamp in nanoseconds
    long executionTimestampNs();

    /// ClOrdId carried from the original `MatchingCommand` (Feature 028).
    ///
    /// @return the client order ID
    String clOrdId();

    /// Fill identity assigned by `ClobMatchingEngine` for each matched fill pair (Feature 022).
    /// Both events in the same fill pair share the same `fillId`.
    /// Used by the session layer to set TradeReportID (tag 1003) so the admin layer can
    /// reference fills for bust/correction.
    /// Returns 0 for non-fill events and for auction fills.
    ///
    /// @return the fill ID, or 0
    default long fillId() {
        return 0;
    }

    /// The type of the request this event refuses (T-0219): [CommandType#CANCEL] or
    /// [CommandType#CANCEL_REPLACE] wire value, or 0 when the event is not a refusal.
    ///
    /// A refusal is reported with `execType` = [ExecType#REJECTED] **and** a non-zero refused
    /// command type. It means the request was not applied and the order is unchanged: still
    /// open if it was open. A consumer that treats `REJECTED` as the end of an order must
    /// check [#isRequestRefusal()] first.
    ///
    /// @return the refused request's command type, or 0
    default int refusedCommandType() {
        return 0;
    }

    /// Why the request was refused (T-0219): a [RefusalReason] wire value, or 0 when the event
    /// is not a refusal.
    ///
    /// @return the refusal reason wire value, or 0
    default int refusalReason() {
        return 0;
    }

    /// T-0271: the instrument of the order an execution belongs to (a fill, a bust, a
    /// correction), so that a reader needs no order context to attribute it; 0 where not set.
    ///
    /// @return the instrument id, or 0
    default int instrumentId() {
        return 0;
    }

    /// T-0271: the side of the order an execution belongs to; 0 where not set.
    ///
    /// @return the side wire value, or 0
    default int side() {
        return 0;
    }

    /// T-0271: the account of the order an execution belongs to; 0 where not set.
    ///
    /// @return the account id, or 0
    default int accountId() {
        return 0;
    }

    /// T-0387: whether this is a fill a cancel/replace made against the book as it was applied.
    /// The matching engine reports those fills before the replace's `Replace` event, and the
    /// session layer reports them under the replace's `ClOrdID` where other fills of an order
    /// with a request pending carry the order's last accepted one. Set on the replaced order's
    /// side only (the resting orders' fills answer none of their requests).
    ///
    /// @return `true` for a fill made by the replace being applied
    default boolean isReplaceFill() {
        return false;
    }

    /// T-0522 (ADR 057, section 2): the session of the order the event belongs to, as the
    /// command that entered it gave it (on a matching cluster `(producer << 16) | local number`);
    /// 0 for an event that belongs to no session (a system event, a book event, an end-of-day
    /// cut) and for an event read from a store that does not carry it.
    ///
    /// @return the session, or 0
    default int sessionId() {
        return 0;
    }

    /// T-0269 (ADR 043): the event's place in the matching cluster's output streams, the same in
    /// every process that reads them: `(shard + 1) << 48 | recordNumber`. 0 where the events do not
    /// come from the cluster (the other topologies). An `ExecutionReport` for the event takes its
    /// `ExecID` from it, so a report sent again carries the same `ExecID`.
    ///
    /// @return the stream identity, or 0
    default long streamEventId() {
        return 0L;
    }

    /// T-0511 (ADR 054): the incarnation of the matching shard's log that the event's record belongs
    /// to: a random number that a log keeps until it is emptied or forked. With the shard and the
    /// record number of [#streamEventId] it names the record for good, and with [#fillId] the trade:
    /// a fill's incarnation is its record's. The `ExecID` and the trade id of the event's report are
    /// made from it ([VenueIds]). 0 where the events do not come from the cluster.
    ///
    /// @return the log incarnation, or 0
    default long logIncarnation() {
        return 0L;
    }

    /// Returns whether this event reports a refused cancel or cancel/replace request rather
    /// than something that happened to the order.
    ///
    /// @return `true` if [#refusedCommandType()] is set
    default boolean isRequestRefusal() {
        return refusedCommandType() != 0;
    }

    /// T-0606 (ADR 064, section 1): the firm of the order a fill belongs to, as its command gave it;
    /// 0 where not set (an event that is not a fill, an order of no firm, a store that does not carry it).
    ///
    /// @return the firm id, or 0
    default int firmId() {
        return 0;
    }

    /// T-0606 (ADR 064, section 1): the `ExecInst` flags of the order a fill belongs to
    /// ([com.soliscode.market.api.features.ExecInstFlags]), as its command gave them; 0 where not set.
    ///
    /// @return the flags, or 0
    default int execInstFlags() {
        return 0;
    }

    /// T-0606 (ADR 064): the `ClOrdID` as bytes, without a `String`: writes at most `dst.length` of its
    /// bytes into `dst` and returns how many. Events that hold the bytes override it; this default reads
    /// [#clOrdId()].
    ///
    /// @param dst where the bytes go
    /// @return the number of bytes written
    default int clOrdIdBytes(final byte[] dst) {
        return asciiInto(clOrdId(), dst);
    }

    /// Writes a text's characters as single bytes (ASCII; a wider character keeps its low byte) into `dst`,
    /// at most `dst.length` of them, and stops at a NUL.
    ///
    /// @param text the text, or `null`
    /// @param dst where the bytes go
    /// @return the number of bytes written
    static int asciiInto(final @Nullable CharSequence text, final byte[] dst) {
        if (text == null) {
            return 0;
        }
        int n = Math.min(text.length(), dst.length);
        for (int i = 0; i < n; i++) {
            char c = text.charAt(i);
            if (c == 0) {
                return i;
            }
            dst[i] = (byte) c;
        }
        return n;
    }
}
