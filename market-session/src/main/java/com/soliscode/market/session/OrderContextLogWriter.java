/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.Objects;

import net.openhft.chronicle.bytes.Bytes;
import net.openhft.chronicle.queue.ChronicleQueue;
import net.openhft.chronicle.queue.ExcerptAppender;
import net.openhft.chronicle.queue.ExcerptTailer;
import net.openhft.chronicle.queue.rollcycles.LegacyRollCycles;
import net.openhft.chronicle.wire.DocumentContext;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.OrderContext;

/// Chronicle Queue-backed writer and replayer for `OrderContextStore` state.
///
/// Appends PUT, REMOVE, and UPDATE_CLORDID records so that the store
/// can be rebuilt from the log after a crash or restart (T-0003 Item 1).
///
/// Record types:
///   0 (PUT)            — full context snapshot written on every `put()` call
///   1 (REMOVE)         — orderId written on every `remove()` call
///   2 (UPDATE_CLORDID) — orderId + newClOrdId written on every `updateClOrdId()` call
///   3 (REPLACE)        — a confirmed replace's terms, in the PUT layout (T-0286)
///   4 (REQUEST)        — a cancel or cancel/replace request accepted for an order (T-0378)
///   5 (REQUEST_END)    — orderId + the request's ClOrdID, when that request is resolved (T-0378)
///   6 (FILL_STATE)     — an order's fill state as of a journal position, after the rebuild (T-0389)
///
/// An older reader skips a record type it does not know, with a WARN.
///
/// Thread safety: append methods are safe to call from multiple session-dispatcher
/// threads concurrently — each thread gets its own `ExcerptAppender` via ThreadLocal.
/// `replayInto()` is called from the recovery thread before any session thread starts.
public final class OrderContextLogWriter implements AutoCloseable {

    static final byte RECORD_PUT            = 0;
    static final byte RECORD_REMOVE         = 1;
    static final byte RECORD_UPDATE_CLORDID = 2;
    /// T-0286: a confirmed replace: the order's new terms, in the PUT record's layout.
    static final byte RECORD_REPLACE        = 3;
    /// T-0378: a pending cancel or cancel/replace request; see [#appendRequest].
    static final byte RECORD_REQUEST        = 4;
    /// T-0378: the end of a request; see [#appendRequestEnd].
    static final byte RECORD_REQUEST_END    = 5;
    /// T-0389: an order's fill state after the start-up rebuild; see [#appendFillState].
    static final byte RECORD_FILL_STATE     = 6;

    private static final Logger LOG = LoggerFactory.getLogger(OrderContextLogWriter.class);

    private final ChronicleQueue queue;
    // Per writer and per thread, not static: an appender belongs to this writer's queue, and a
    // Chronicle appender may be used only by the thread that made it.
    @SuppressWarnings("ThreadLocalUsage")
    private final ThreadLocal<ExcerptAppender> appenderLocal = new ThreadLocal<>();

    /// Creates a writer backed by the Chronicle Queue at the given directory.
    ///
    /// @param logDir filesystem path for the context log directory
    public OrderContextLogWriter(final String logDir) {
        this.queue = ChronicleQueue.singleBuilder(logDir)
                .rollCycle(LegacyRollCycles.DAILY)
                .build();
    }

    /// Appends a full context snapshot (PUT record) for a new order.
    ///
    /// @param ctx the context to persist
    public void appendPut(final MutableOrderContext ctx) {
        try (DocumentContext dc = appender().writingDocument()) {
            Bytes<?> b = Objects.requireNonNull(dc.wire()).bytes();
            b.writeByte(RECORD_PUT);
            writePutFields(b, ctx);
        }
    }

    /// Appends a REMOVE record for the given orderId.
    ///
    /// @param orderId the server-assigned order identifier
    public void appendRemove(final long orderId) {
        try (DocumentContext dc = appender().writingDocument()) {
            Bytes<?> b = Objects.requireNonNull(dc.wire()).bytes();
            b.writeByte(RECORD_REMOVE);
            b.writeLong(orderId);
        }
    }

    /// Appends an UPDATE_CLORDID record.
    ///
    /// @param orderId    the server-assigned order identifier
    /// @param newClOrdId the replacement client order identifier
    public void appendUpdateClOrdId(final long orderId, final String newClOrdId) {
        try (DocumentContext dc = appender().writingDocument()) {
            Bytes<?> b = Objects.requireNonNull(dc.wire()).bytes();
            b.writeByte(RECORD_UPDATE_CLORDID);
            b.writeLong(orderId);
            b.writeUtf8(newClOrdId);
        }
    }

    /// T-0286 — Appends a REPLACE record: the order's terms after a confirmed replace, in the
    /// PUT record's layout. Replay gives the order these terms and leaves its fill state alone.
    ///
    /// @param ctx the context, with its new terms
    public void appendReplace(final MutableOrderContext ctx) {
        try (DocumentContext dc = appender().writingDocument()) {
            Bytes<?> b = Objects.requireNonNull(dc.wire()).bytes();
            b.writeByte(RECORD_REPLACE);
            writePutFields(b, ctx);
        }
    }

    /// T-0378 — Appends a REQUEST record: a cancel or cancel/replace request accepted for an order
    /// and forwarded, with what a report or a refusal of it needs after a restart (the order's
    /// `ClOrdID` before it, the overrides a refusal puts back, a replace's terms). Written before
    /// the request's rename, so replay finds the order under its prior `ClOrdID`. The exposure the
    /// request changed is not written (see [PendingRequestCodec]).
    ///
    /// @param orderId the order
    /// @param request the request
    public void appendRequest(final long orderId, final MutableOrderContext.PendingRequest request) {
        try (DocumentContext dc = appender().writingDocument()) {
            Bytes<?> b = Objects.requireNonNull(dc.wire()).bytes();
            b.writeByte(RECORD_REQUEST);
            b.writeLong(orderId);
            b.writeBoolean(request.cancelReplace());
            b.writeUtf8(request.requestClOrdId());
            b.writeUtf8(request.priorClOrdId());
            b.writeUtf8(request.priorPrevClOrdId());
            b.writeBoolean(request.priorPegOverridden());
            b.writeByte(request.priorPegType());
            b.writeInt(request.priorPegOffset());
            b.writeLong(request.priorPegLimitPrice());
            b.writeBoolean(request.priorExecInstOverridden());
            b.writeInt(request.priorExecInst());
            OrderContext terms = request.replacement();
            b.writeBoolean(terms != null);
            if (terms != null) {
                writeTerms(b, terms); // last: its layout is its own
            }
        }
    }

    /// T-0378 — Appends a REQUEST_END record: the order's request named by its `ClOrdID` is
    /// resolved (answered, refused, or never forwarded). Replay ends the order's request only
    /// if it is that one, and undoes it if it was refused.
    ///
    /// @param orderId the order
    /// @param requestClOrdId the request's `ClOrdID`
    /// @param refused whether the request was undone (refused, or its dispatch failed)
    public void appendRequestEnd(final long orderId, final String requestClOrdId, final boolean refused) {
        try (DocumentContext dc = appender().writingDocument()) {
            Bytes<?> b = Objects.requireNonNull(dc.wire()).bytes();
            b.writeByte(RECORD_REQUEST_END);
            b.writeLong(orderId);
            b.writeUtf8(requestClOrdId);
            b.writeBoolean(refused);
        }
    }

    /// T-0389 — Appends a FILL_STATE record: the order's cumulative quantity and notional, leaves
    /// and closed status, as of a position in matching's event journal (ADR 045). Written by the
    /// start-up rebuild for each order it changed, before rebuild-from moves past those events;
    /// replay restores the state, and the next rebuild applies only the order's events after the
    /// position, so a restart between the two applies none of them twice.
    ///
    /// @param ctx the order's context
    /// @param asOf the journal position the state is as of
    public void appendFillState(final MutableOrderContext ctx, final long asOf) {
        try (DocumentContext dc = appender().writingDocument()) {
            Bytes<?> b = Objects.requireNonNull(dc.wire()).bytes();
            b.writeByte(RECORD_FILL_STATE);
            b.writeLong(ctx.orderId());
            b.writeLong(ctx.cumQty());
            b.writeLong(ctx.cumNotionalHi());
            b.writeLong(ctx.cumNotionalLo());
            b.writeLong(ctx.leavesQty());
            b.writeByte((byte) ctx.closedStatus()); // an ASCII ExecType, or 0
            b.writeLong(asOf);
        }
    }

    /// Reads all records from the beginning of the log and rebuilds the
    /// given store. Calls `putDirect`, `removeDirect`, and
    /// `updateClOrdIdDirect` to bypass log writes during replay.
    ///
    /// Called once during recovery, before `EventLogCatchUpReader.catchUp()`.
    ///
    /// @param store the store to populate
    public void replayInto(final OrderContextStore store) {
        long eventCount = 0;
        try (ExcerptTailer tailer = queue.createTailer()) {
            while (replayNext(tailer, store)) {
                eventCount++;
            }
        }
        LOG.info("OrderContext log replay complete: {} records", eventCount);
    }

    /// Replays the tailer's next record into the store.
    ///
    /// @return `false` at the end of the log (no record, or an empty one)
    private static boolean replayNext(final ExcerptTailer tailer, final OrderContextStore store) {
        try (DocumentContext dc = tailer.readingDocument()) {
            return replayDocument(dc, store);
        }
    }

    /// Replays the record `dc` holds into the store.
    ///
    /// @return `false` when it holds none (no record, or an empty one)
    private static boolean replayDocument(final DocumentContext dc, final OrderContextStore store) {
        if (!dc.isPresent() || dc.wire() == null) {
            return false;
        }
        Bytes<?> b = dc.wire().bytes();
        if (b.readRemaining() == 0) {
            return false;
        }
        replayRecord(b.readByte(), b, store);
        return true;
    }

    private static void replayRecord(final byte recordType, final Bytes<?> b, final OrderContextStore store) {
        switch (recordType) {
            case RECORD_PUT -> store.putDirect(readPutFields(b));
            case RECORD_REMOVE -> store.removeDirect(b.readLong());
            case RECORD_REPLACE -> store.replacedDirect(readPutFields(b));
            case RECORD_REQUEST -> {
                long orderId = b.readLong();
                store.requestDirect(orderId, readRequest(b));
            }
            case RECORD_REQUEST_END -> replayRequestEnd(b, store);
            case RECORD_FILL_STATE -> replayFillState(b, store);
            case RECORD_UPDATE_CLORDID -> {
                long orderId = b.readLong();
                String newClOrdId = readNullableUtf8(b);
                if (newClOrdId != null) {
                    store.updateClOrdIdDirect(orderId, newClOrdId);
                }
            }
            default -> LOG.warn(
                    "Unknown OrderContext log record type {}, skipping",
                    recordType);
        }
    }

    private static void replayRequestEnd(final Bytes<?> b, final OrderContextStore store) {
        long orderId = b.readLong();
        String requestClOrdId = readNullableUtf8(b);
        boolean refused = b.readBoolean();
        if (requestClOrdId != null) {
            store.requestEndedDirect(orderId, requestClOrdId, refused);
        }
    }

    private static void replayFillState(final Bytes<?> b, final OrderContextStore store) {
        long orderId = b.readLong();
        long cum = b.readLong();
        long notionalHi = b.readLong();
        long notionalLo = b.readLong();
        long leaves = b.readLong();
        char closed = (char) b.readByte();
        long asOf = b.readLong();
        store.fillStateDirect(orderId, cum, notionalHi, notionalLo, leaves, closed, asOf);
    }

    private void writePutFields(final Bytes<?> b, final MutableOrderContext ctx) {
        b.writeLong(ctx.orderId());
        b.writeInt(ctx.instrumentId());
        b.writeInt(ctx.sessionId());
        b.writeByte((byte) ctx.side());
        b.writeByte((byte) ctx.orderType());
        b.writeByte((byte) ctx.timeInForce());
        b.writeLong(ctx.price());
        b.writeLong(ctx.quantity());
        b.writeLong(ctx.displayQuantity());
        b.writeLong(ctx.minQuantity());
        b.writeInt(ctx.accountId());
        b.writeInt(ctx.firmId());
        b.writeLong(ctx.gtdExpireAt());
        b.writeLong(ctx.receiptTimestampNs());
        b.writeLong(ctx.stopPx());
        b.writeByte(ctx.pegType());
        b.writeInt(ctx.pegOffset());
        b.writeLong(ctx.pegLimitPrice());
        b.writeUtf8(ctx.clOrdId());
        b.writeUtf8(ctx.symbol());
        b.writeUtf8(ctx.account() != null ? ctx.account() : "");
        b.writeUtf8(ctx.expireDate() != null ? ctx.expireDate() : "");
        // Feature 035 T1-5: persist participant SenderCompID so recovery
        // restores ownership for cancel/replace by senderCompID + clOrdID.
        b.writeUtf8(ctx.senderCompID() != null ? ctx.senderCompID() : "");
    }

    private static MutableOrderContext readPutFields(final Bytes<?> b) {
        long orderId        = b.readLong();
        int instrumentId    = b.readInt();
        int sessionId       = b.readInt();
        int side            = b.readByte();
        int orderType       = b.readByte();
        int timeInForce     = b.readByte();
        long price          = b.readLong();
        long quantity       = b.readLong();
        long displayQty     = b.readLong();
        long minQty         = b.readLong();
        int accountId       = b.readInt();
        int firmId          = b.readInt();
        long gtdExpireAt    = b.readLong();
        long receiptTsNs    = b.readLong();
        long stopPx         = b.readLong();
        byte pegType        = b.readByte();
        int pegOffset       = b.readInt();
        long pegLimitPrice  = b.readLong();
        String clOrdId      = readNullableUtf8(b);
        String symbol       = readNullableUtf8(b);
        String accountStr   = readNullableUtf8(b);
        String expireDateStr = readNullableUtf8(b);
        // Feature 035 T1-5: senderCompID is appended by writePutFields
        // for new records. Older records (pre-Feature-035) end here;
        // readUtf8 returns false (length not present) and the field
        // is treated as null.
        String senderCompIdStr = b.readRemaining() > 0 ? readNullableUtf8(b) : null;

        OrderContext immutable = new OrderContext(
                orderId,
                orEmpty(clOrdId),
                instrumentId, sessionId,
                side, orderType, timeInForce,
                price, quantity, displayQty, minQty,
                accountId, firmId,
                gtdExpireAt, receiptTsNs,
                emptyToNull(expireDateStr),
                stopPx, pegType, pegOffset, pegLimitPrice, 0);

        return new MutableOrderContext(
                immutable,
                orEmpty(symbol),
                emptyToNull(accountStr),
                emptyToNull(senderCompIdStr));
    }

    /// A string read from the log, `""` for one written as null.
    private static String orEmpty(final @Nullable String value) {
        return value != null ? value : "";
    }

    /// A string read from the log, `null` for one written as null or empty.
    private static @Nullable String emptyToNull(final @Nullable String value) {
        return value != null && !value.isEmpty() ? value : null;
    }

    private static MutableOrderContext.PendingRequest readRequest(final Bytes<?> b) {
        boolean cancelReplace = b.readBoolean();
        String requestClOrdId = readNullableUtf8(b);
        String priorClOrdId = readNullableUtf8(b);
        String priorPrevClOrdId = readNullableUtf8(b);
        boolean priorPegOverridden = b.readBoolean();
        byte priorPegType = b.readByte();
        int priorPegOffset = b.readInt();
        long priorPegLimitPrice = b.readLong();
        boolean priorExecInstOverridden = b.readBoolean();
        int priorExecInst = b.readInt();
        OrderContext terms = b.readBoolean() ? readTerms(b) : null;
        return PendingRequestCodec.recovered(cancelReplace, requestClOrdId != null ? requestClOrdId : "",
                priorClOrdId != null ? priorClOrdId : "", priorPrevClOrdId, priorPegOverridden, priorPegType,
                priorPegOffset, priorPegLimitPrice, priorExecInstOverridden, priorExecInst, terms);
    }

    /// T-0378: a replace's terms, `ExecInst` included (unlike the PUT layout).
    private static void writeTerms(final Bytes<?> b, final OrderContext terms) {
        b.writeLong(terms.orderId());
        b.writeInt(terms.instrumentId());
        b.writeInt(terms.sessionId());
        b.writeByte((byte) terms.side());
        b.writeByte((byte) terms.orderType());
        b.writeByte((byte) terms.timeInForce());
        b.writeLong(terms.price());
        b.writeLong(terms.quantity());
        b.writeLong(terms.displayQuantity());
        b.writeLong(terms.minQuantity());
        b.writeInt(terms.accountId());
        b.writeInt(terms.firmId());
        b.writeLong(terms.gtdExpireAt());
        b.writeLong(terms.receiptTimestampNs());
        b.writeLong(terms.stopPx());
        b.writeByte(terms.pegType());
        b.writeInt(terms.pegOffset());
        b.writeLong(terms.pegLimitPrice());
        b.writeInt(terms.execInst());
        b.writeUtf8(terms.clOrdId());
        b.writeUtf8(terms.expireDate());
    }

    private static OrderContext readTerms(final Bytes<?> b) {
        long orderId = b.readLong();
        int instrumentId = b.readInt();
        int sessionId = b.readInt();
        int side = b.readByte();
        int orderType = b.readByte();
        int timeInForce = b.readByte();
        long price = b.readLong();
        long quantity = b.readLong();
        long displayQty = b.readLong();
        long minQty = b.readLong();
        int accountId = b.readInt();
        int firmId = b.readInt();
        long gtdExpireAt = b.readLong();
        long receiptTsNs = b.readLong();
        long stopPx = b.readLong();
        byte pegType = b.readByte();
        int pegOffset = b.readInt();
        long pegLimitPrice = b.readLong();
        int execInst = b.readInt();
        String clOrdId = readNullableUtf8(b);
        String expireDate = readNullableUtf8(b);
        return new OrderContext(orderId, clOrdId != null ? clOrdId : "", instrumentId, sessionId, side, orderType,
                timeInForce, price, quantity, displayQty, minQty, accountId, firmId, gtdExpireAt, receiptTsNs,
                expireDate, stopPx, pegType, pegOffset, pegLimitPrice, execInst);
    }

    private static @Nullable String readNullableUtf8(final Bytes<?> b) {
        StringBuilder sb = new StringBuilder();
        boolean present = b.readUtf8(sb);
        return present ? sb.toString() : null;
    }

    private ExcerptAppender appender() {
        ExcerptAppender a = appenderLocal.get();
        if (a == null) {
            a = queue.createAppender();
            appenderLocal.set(a);
        }
        return a;
    }

    @Override
    public void close() {
        queue.close();
    }
}
