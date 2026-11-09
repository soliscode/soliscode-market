package com.soliscode.market.session;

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
            Bytes<?> b = dc.wire().bytes();
            b.writeByte(RECORD_PUT);
            writePutFields(b, ctx);
        }
    }

    /// Appends a REMOVE record for the given orderId.
    ///
    /// @param orderId the server-assigned order identifier
    public void appendRemove(final long orderId) {
        try (DocumentContext dc = appender().writingDocument()) {
            Bytes<?> b = dc.wire().bytes();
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
            Bytes<?> b = dc.wire().bytes();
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
            Bytes<?> b = dc.wire().bytes();
            b.writeByte(RECORD_REPLACE);
            writePutFields(b, ctx);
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
            while (true) {
                try (DocumentContext dc = tailer.readingDocument()) {
                    if (!dc.isPresent() || dc.wire() == null) {
                        break;
                    }
                    Bytes<?> b = dc.wire().bytes();
                    if (b.readRemaining() == 0) {
                        break;
                    }
                    byte recordType = b.readByte();
                    switch (recordType) {
                        case RECORD_PUT -> {
                            MutableOrderContext ctx = readPutFields(b);
                            store.putDirect(ctx);
                        }
                        case RECORD_REMOVE -> {
                            long orderId = b.readLong();
                            store.removeDirect(orderId);
                        }
                        case RECORD_REPLACE -> store.replacedDirect(readPutFields(b));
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
                    eventCount++;
                }
            }
        }
        LOG.info("OrderContext log replay complete: {} records", eventCount);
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

    private MutableOrderContext readPutFields(final Bytes<?> b) {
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
                clOrdId != null ? clOrdId : "",
                instrumentId, sessionId,
                side, orderType, timeInForce,
                price, quantity, displayQty, minQty,
                accountId, firmId,
                gtdExpireAt, receiptTsNs,
                (expireDateStr != null && !expireDateStr.isEmpty()) ? expireDateStr : null,
                stopPx, pegType, pegOffset, pegLimitPrice, 0);

        String resolvedAccount = (accountStr != null && !accountStr.isEmpty())
                ? accountStr : null;
        String resolvedSenderCompId = (senderCompIdStr != null && !senderCompIdStr.isEmpty())
                ? senderCompIdStr : null;
        return new MutableOrderContext(
                immutable,
                symbol != null ? symbol : "",
                resolvedAccount,
                resolvedSenderCompId);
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
