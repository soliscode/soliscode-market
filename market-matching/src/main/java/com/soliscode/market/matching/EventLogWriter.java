package com.soliscode.market.matching;

import net.openhft.chronicle.bytes.Bytes;
import net.openhft.chronicle.queue.ChronicleQueue;
import net.openhft.chronicle.queue.ExcerptAppender;
import net.openhft.chronicle.queue.rollcycles.LegacyRollCycles;
import net.openhft.chronicle.wire.DocumentContext;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.EventJournal;
import com.soliscode.market.api.MatchingEvent;

/// Writes [MatchingEvent] frames to a Chronicle Queue event log.
///
/// One instance per matching shard. Called from `InstrumentProcessor.routeEvent()`
/// after creating a MatchingEvent. Normally runs on the matching thread, but
/// admin bust/correction commands may arrive from the main thread — the
/// ThreadLocal appender ensures each calling thread owns its own Chronicle
/// StoreAppender and avoids ThreadingIllegalStateException.
///
/// Returns the Chronicle Queue index after each append, which is used as
/// `eventSeqNo` for duplicate event detection (Rule P-17).
///
/// On append failure: logs FATAL and throws, causing the calling thread to exit.
/// The event log is the audit record -- gaps are unacceptable (Rule P-04).
///
/// Thread safety: thread-safe via per-thread appenders (ThreadLocal).
public final class EventLogWriter implements AutoCloseable, EventJournal {

    private static final Logger LOG =
            LoggerFactory.getLogger(EventLogWriter.class);

    private final ChronicleQueue queue;
    /// Per-thread appender: Chronicle Queue's StoreAppender has thread affinity —
    /// each thread must use its own instance. ThreadLocal ensures each calling
    /// thread (matching thread or admin-command thread) owns its own appender.
    private final ThreadLocal<ExcerptAppender> appenderLocal;

    /// Creates an event log writer backed by the Chronicle Queue at the
    /// given directory path.
    ///
    /// @param eventLogDir filesystem path for the event log directory
    public EventLogWriter(final String eventLogDir) {
        this.queue = ChronicleQueue.singleBuilder(eventLogDir)
                .rollCycle(LegacyRollCycles.DAILY)
                .build();
        this.appenderLocal = ThreadLocal.withInitial(queue::createAppender);
    }

    /// Appends a [MatchingEvent] to the event log.
    ///
    /// Encodes all event fields into the Chronicle Queue entry using
    /// Chronicle Wire binary format. Returns the Chronicle Queue index
    /// which becomes the event's `eventSeqNo`.
    ///
    /// This method is on the hot path and must not allocate heap objects
    /// per call. All buffers are internal to Chronicle Queue's
    /// memory-mapped I/O.
    ///
    /// @param event the matching event to append
    /// @return the Chronicle Queue index of the appended entry
    /// @throws RuntimeException if the append fails (FATAL -- caller
    ///         must terminate)
    @Override
    public long append(final MatchingEvent event) {
        ExcerptAppender appender = appenderLocal.get();
        try (DocumentContext dc = appender.writingDocument()) {
            Bytes<?> bytes = dc.wire().bytes();
            bytes.writeInt(event.eventType());
            bytes.writeLong(event.orderId());
            bytes.writeInt(event.execType());
            bytes.writeLong(event.fillPrice());
            bytes.writeLong(event.fillQuantity());
            bytes.writeLong(event.leavesQuantity());
            bytes.writeLong(event.cumulativeQuantity());
            bytes.writeLong(event.eventSeqNo());
            bytes.writeLong(event.receiptTimestampNs());
            bytes.writeLong(event.executionTimestampNs());
            String clOrdId = event.clOrdId();
            if (clOrdId == null) {
                clOrdId = "";
            }
            bytes.writeUtf8(clOrdId);
            bytes.writeLong(event.fillId()); // T-0209
            bytes.writeByte((byte) event.refusedCommandType()); // T-0219
            bytes.writeByte((byte) event.refusalReason());
            bytes.writeInt(event.instrumentId()); // T-0271
            bytes.writeInt(event.accountId());
            bytes.writeByte((byte) event.side());
            bytes.writeByte((byte) (event.isReplaceFill() ? 1 : 0)); // T-0387
            return appender.lastIndexAppended();
        } catch (final Exception e) {
            LOG.error("FATAL: Event log append failed", e);
            throw new RuntimeException(
                    "Event log append failed -- matching thread must exit", e);
        }
    }

    /// Returns the Chronicle Queue index of the last appended entry on the
    /// current thread's appender.
    /// Used during recovery to determine the event log tail position.
    ///
    /// @return the last appended index, or -1 if no entries have been
    ///         appended on this thread
    public long lastIndexAppended() {
        try {
            return appenderLocal.get().lastIndexAppended();
        } catch (final IllegalStateException e) {
            return -1L;
        }
    }

    /// Returns the underlying Chronicle Queue for tailer creation
    /// during recovery.
    ///
    /// @return the Chronicle Queue instance
    ChronicleQueue queue() {
        return queue;
    }

    @Override
    public void close() {
        queue.close();
    }
}
