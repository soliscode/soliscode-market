/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.Objects;

import net.openhft.chronicle.bytes.Bytes;
import net.openhft.chronicle.queue.ChronicleQueue;
import net.openhft.chronicle.queue.ExcerptAppender;
import net.openhft.chronicle.queue.ExcerptTailer;
import net.openhft.chronicle.queue.TailerDirection;
import net.openhft.chronicle.queue.rollcycles.LegacyRollCycles;
import net.openhft.chronicle.wire.DocumentContext;

import org.jspecify.annotations.Nullable;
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
/// T-0404: each record ends with the sequence number of the command that wrote it and its index
/// within the command ([CommandEventStamp]); 0 and -1 for a record no command counts. Recovery
/// reads the last of them back ([#scanTail]) to find the events a command logged before a stop did
/// not get to write, and writes them ([#recoverCommand]).
///
/// Thread safety: thread-safe via per-thread appenders (ThreadLocal). The stamp is the stamping
/// thread's: another thread's records are not counted.
public final class EventLogWriter implements AutoCloseable, EventJournal, CommandEventStamp {

    private static final Logger LOG =
            LoggerFactory.getLogger(EventLogWriter.class);

    /// The fixed fields before the ClOrdID: two ints and eight longs.
    private static final int FIXED_BYTES = 2 * Integer.BYTES + 8 * Long.BYTES;
    /// After the ClOrdID: fill id, refusal, attribution, replace-fill byte and T-0404's stamp.
    private static final int TRAILER_BYTES = Long.BYTES + 2 + 9 + 1 + Long.BYTES + Integer.BYTES;

    /// T-0606: each thread's buffer for a ClOrdID's bytes, so that a fill's is written without a `String`.
    private static final ThreadLocal<byte[]> CL_ORD_ID = ThreadLocal.withInitial(
            () -> new byte[MatchingEvent.CL_ORD_ID_BYTES]);

    private final ChronicleQueue queue;
    /// Per-thread appender: Chronicle Queue's StoreAppender has thread affinity —
    /// each thread must use its own instance. ThreadLocal ensures each calling
    /// thread (matching thread or admin-command thread) owns its own appender.
    private final ThreadLocal<ExcerptAppender> appenderLocal;

    // T-0404: the command being applied. Written and read on the stamping thread; another thread
    // reads stampThread only to find that it is not it, so a stale value does no harm.
    private @Nullable Thread stampThread;
    private long stampSeqNo;
    private int nextIndex;
    private int pauseDepth;

    // T-0404: the recovered command whose first `recoverWritten` records are in the log already.
    private long recoverSeqNo;
    private int recoverWritten;
    private int recoverSeen;
    private boolean recoverDiverged;
    private final MatchingEventIdentity recoverLast = new MatchingEventIdentity();

    /// Test hook: appends left before one throws, as a stop would leave the log; -1 for never.
    private int appendsUntilFailure = -1;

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
    /// @throws IllegalStateException if the append fails (FATAL -- caller
    ///         must terminate)
    @Override
    public long append(final MatchingEvent event) {
        long seqNo = 0L;
        int index = -1;
        if (pauseDepth == 0 && stampThread == Thread.currentThread()) {
            seqNo = stampSeqNo;
            index = nextIndex++;
            if (seqNo == recoverSeqNo && !admitRecovered(event, index)) {
                return -1L; // T-0404: in the log already
            }
        }
        if (appendsUntilFailure >= 0 && appendsUntilFailure-- == 0) {
            throw new SimulatedStop();
        }
        ExcerptAppender appender = appenderLocal.get();
        try (DocumentContext dc = appender.writingDocument()) {
            Bytes<?> bytes = Objects.requireNonNull(dc.wire()).bytes();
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
            // T-0606: the ClOrdID's bytes (ASCII, so the same as its UTF-8), with no String made for a fill's.
            byte[] clOrdId = CL_ORD_ID.get();
            int clOrdIdLength = event.clOrdIdBytes(clOrdId);
            bytes.writeStopBit(clOrdIdLength);
            bytes.write(clOrdId, 0, clOrdIdLength);
            bytes.writeLong(event.fillId()); // T-0209
            bytes.writeByte((byte) event.refusedCommandType()); // T-0219
            bytes.writeByte((byte) event.refusalReason());
            bytes.writeInt(event.instrumentId()); // T-0271
            bytes.writeInt(event.accountId());
            bytes.writeByte((byte) event.side());
            bytes.writeByte((byte) (event.isReplaceFill() ? 1 : 0)); // T-0387
            bytes.writeLong(seqNo); // T-0404
            bytes.writeInt(index);
            bytes.writeInt(event.firmId()); // T-0606: a fill's order's firm and ExecInst flags
            bytes.writeByte((byte) event.execInstFlags());
            return appender.lastIndexAppended();
        } catch (final Exception e) {
            LOG.error("FATAL: Event log append failed", e);
            throw new IllegalStateException(
                    "Event log append failed -- matching thread must exit", e);
        }
    }

    @Override
    public void begin(final long seqNo) {
        stampThread = Thread.currentThread();
        stampSeqNo = seqNo;
        nextIndex = 0;
        pauseDepth = 0;
    }

    @Override
    public void end() {
        stampThread = null;
        stampSeqNo = 0L;
    }

    @Override
    public void pause() {
        pauseDepth++;
    }

    @Override
    public void resume() {
        if (pauseDepth > 0) {
            pauseDepth--;
        }
    }

    /// T-0404: the next application of command `seqNo` is a recovery's, and its first `written`
    /// counted records are in the log already: they are not written again, and the last of them is
    /// compared with `last`, the record read back ([#scanTail]). If they differ, nothing more of the
    /// command is written ([#endRecoveredCommand] says so).
    ///
    /// @param seqNo the command
    /// @param written how many of its counted records the log holds
    /// @param last the last of them
    void recoverCommand(final long seqNo, final int written, final MatchingEventIdentity last) {
        recoverSeqNo = seqNo;
        recoverWritten = written;
        recoverSeen = 0;
        recoverDiverged = false;
        recoverLast.copyOf(last);
    }

    /// T-0404: ends [#recoverCommand].
    ///
    /// @return how the command's records compared with those in the log
    RecoveredCommand endRecoveredCommand() {
        RecoveredCommand outcome = recoverDiverged ? RecoveredCommand.DIVERGED
                : recoverSeen < recoverWritten ? RecoveredCommand.FEWER : RecoveredCommand.MATCHED;
        recoverSeqNo = 0L;
        return outcome;
    }

    /// How a recovered command's records compared with those the log held ([#recoverCommand]).
    enum RecoveredCommand {
        /// The command made again the records the log holds; the rest were written.
        MATCHED,
        /// The last record the log holds differs from the one made again: nothing more was written.
        DIVERGED,
        /// The command made fewer counted records than the log holds: nothing more was written.
        FEWER
    }

    private boolean admitRecovered(final MatchingEvent event, final int index) {
        recoverSeen = index + 1;
        if (index < recoverWritten - 1) {
            return false;
        }
        if (index == recoverWritten - 1) {
            if (!recoverLast.matches(event)) {
                recoverDiverged = true;
            }
            return false;
        }
        return !recoverDiverged;
    }

    /// T-0404: writes the recovery fence, in the full record layout: event type
    /// [MatchingRecoveryCoordinator#RECOVERY_FENCE_EVENT_TYPE], the marker as its ClOrdID, and as its
    /// stamp the last command recovery applied (index -1), so that a later recovery reading back
    /// from the tail knows every command up to it has its records.
    ///
    /// @param lastSeqNo the last command applied
    /// @param marker the fence's ClOrdID text
    void appendFence(final long lastSeqNo, final String marker) {
        ExcerptAppender appender = appenderLocal.get();
        try (DocumentContext dc = appender.writingDocument()) {
            Bytes<?> bytes = Objects.requireNonNull(dc.wire()).bytes();
            bytes.writeInt(MatchingRecoveryCoordinator.RECOVERY_FENCE_EVENT_TYPE);
            bytes.writeLong(0L); // orderId
            bytes.writeInt(0);   // execType
            bytes.writeLong(0L); // fillPrice
            bytes.writeLong(0L); // fillQuantity
            bytes.writeLong(0L); // leavesQuantity
            bytes.writeLong(0L); // cumulativeQuantity
            bytes.writeLong(0L); // eventSeqNo
            bytes.writeLong(0L); // receiptTimestampNs
            bytes.writeLong(0L); // executionTimestampNs
            bytes.writeUtf8(marker);
            bytes.writeLong(0L); // fillId
            bytes.writeByte((byte) 0); // refusal
            bytes.writeByte((byte) 0);
            bytes.writeInt(0); // instrumentId, accountId, side
            bytes.writeInt(0);
            bytes.writeByte((byte) 0);
            bytes.writeByte((byte) 0); // replaceFill
            bytes.writeLong(lastSeqNo);
            bytes.writeInt(-1);
        }
    }

    /// T-0404: reads the log back from its tail to the last record that says how far its commands'
    /// records go: a counted record (its command, its index and what it was), or a fence written
    /// since T-0404 (every command up to the one it names has its records). Records no command
    /// counts are passed over. A record written before T-0404, or the start of the log, ends the
    /// scan with nothing known. A record left half written by a process that stopped inside it is
    /// not seen (`EventLogWriterStampTest`).
    ///
    /// @return what the tail says
    TailScan scanTail() {
        TailScan scan = new TailScan();
        try (ExcerptTailer tailer = queue.createTailer().direction(TailerDirection.BACKWARD).toEnd()) {
            while (true) {
                try (DocumentContext dc = tailer.readingDocument()) {
                    if (!dc.isPresent()) {
                        return scan;
                    }
                    if (readTail(Objects.requireNonNull(dc.wire()).bytes(), scan)) {
                        return scan;
                    }
                }
            }
        }
    }

    /// Reads one record into `scan`.
    ///
    /// @return `true` once the record ends the scan
    private static boolean readTail(final Bytes<?> bytes, final TailScan scan) {
        if (bytes.readRemaining() < FIXED_BYTES) {
            return true; // written before T-0404: nothing known
        }
        int eventType = bytes.readInt();
        long orderId = bytes.readLong();
        int execType = bytes.readInt();
        bytes.readSkip(Long.BYTES); // fillPrice
        long fillQuantity = bytes.readLong();
        long leavesQuantity = bytes.readLong();
        bytes.readSkip(4L * Long.BYTES); // cumulativeQuantity, eventSeqNo, both timestamps
        if (bytes.readRemaining() == 0) {
            return true;
        }
        long clOrdIdLength = bytes.readStopBit();
        if (clOrdIdLength > 0) {
            bytes.readSkip(clOrdIdLength);
        }
        if (bytes.readRemaining() < TRAILER_BYTES) {
            return true; // written before T-0404
        }
        long fillId = bytes.readLong();
        bytes.readSkip(2L + 9L + 1L); // refusal, attribution, replaceFill
        long seqNo = bytes.readLong();
        int index = bytes.readInt();
        if (eventType == MatchingRecoveryCoordinator.RECOVERY_FENCE_EVENT_TYPE) {
            scan.fence(seqNo);
            return true;
        }
        if (seqNo <= 0L || index < 0) {
            return false; // not counted: pass over it
        }
        scan.counted(seqNo, index + 1);
        scan.last().set(eventType, orderId, execType, fillId, fillQuantity, leavesQuantity);
        return true;
    }

    /// Test hook: the `n`-th append from now (0 for the next) throws [SimulatedStop], as the log
    /// would look after a stop there. -1 turns it off.
    ///
    /// @param n appends left before the one that throws
    void failAfterAppends(final int n) {
        appendsUntilFailure = n;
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

    /// Test hook: what [#failAfterAppends] throws. An `Error`, so that no `catch (RuntimeException)`
    /// on the way (the matching loop's, recovery's) takes it for a failed command and goes on.
    static final class SimulatedStop extends Error {
        private static final long serialVersionUID = 1L;

        SimulatedStop() {
            super("test: the process stops here");
        }
    }

    @Override
    public void close() {
        queue.close();
    }
}
