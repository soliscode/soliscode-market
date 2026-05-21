package com.soliscode.market.transport.admin;

import java.util.function.Consumer;

import net.openhft.chronicle.bytes.Bytes;
import net.openhft.chronicle.queue.ChronicleQueue;
import net.openhft.chronicle.queue.ExcerptAppender;
import net.openhft.chronicle.queue.ExcerptTailer;
import net.openhft.chronicle.queue.rollcycles.LegacyRollCycles;
import net.openhft.chronicle.wire.DocumentContext;

/// Chronicle-Queue-backed cross-process admin broadcast channel
/// (Feature 031 Phase 2).
///
/// The primary process in Topology B/C writes one `AdminBroadcastFrame`
/// record per admin mutation; every other process (relay, standby, etc.)
/// tails the same queue and applies the records to its local state.
/// Records are written as one Chronicle excerpt each — the queue's own
/// document framing handles length demarcation, so records are read back
/// as whole byte arrays without additional length prefixes.
///
/// Unlike the sequencer command log, this channel carries **decoded**
/// admin events — there is no separate SBE encoding step — because the
/// payload shape (variable-length keys, values, reasons) maps poorly to
/// SBE's fixed-blockLength model.
///
/// Thread safety: `publish()` is thread-safe — it uses `acquireAppender()`
/// which returns a per-thread Chronicle appender. `poll()` is NOT thread-safe;
/// a single daemon tailer thread per process is the intended consumer.
public final class AdminBroadcastChannel implements AutoCloseable {

    private final ChronicleQueue queue;
    private final ExcerptTailer tailer;
    private final byte[] scratch = new byte[AdminBroadcastFrame.MAX_RECORD_BYTES];

    /// Creates a channel backed by a Chronicle Queue at the given path.
    /// Both writer and reader use the same instance in-process (for
    /// tests) — production primary processes only write, production
    /// relay processes only read. The channel is safe to open concurrently
    /// in multiple JVMs on the same directory; Chronicle Queue handles
    /// file-level synchronization.
    ///
    /// @param path filesystem path to the queue directory
    /// @param tailFromStart if true, the tailer begins at the start of the
    ///                      queue (replays all prior records); if false,
    ///                      begins at the current tail (new records only)
    public AdminBroadcastChannel(final String path, final boolean tailFromStart) {
        this.queue = ChronicleQueue.singleBuilder(path)
                .rollCycle(LegacyRollCycles.HOURLY)
                .build();
        this.tailer = queue.createTailer();
        if (tailFromStart) {
            this.tailer.toStart();
        } else {
            this.tailer.toEnd();
        }
    }

    /// Publishes one record to the channel. The bytes are copied into a
    /// Chronicle excerpt; the caller's buffer may be reused after return.
    ///
    /// Thread-safe: `acquireAppender()` returns a thread-local appender so
    /// multiple HTTP worker threads can call this concurrently without
    /// violating Chronicle Queue's thread-affinity constraint.
    ///
    /// @param bytes the encoded record bytes (via `AdminBroadcastFrame.encode`)
    /// @param offset start offset in `bytes`
    /// @param length record length
    /// @return the Chronicle index of the appended excerpt (opaque monotonic)
    public long publish(final byte[] bytes, final int offset, final int length) {
        if (length > AdminBroadcastFrame.MAX_RECORD_BYTES) {
            throw new IllegalArgumentException("record too large: " + length + " > "
                            + AdminBroadcastFrame.MAX_RECORD_BYTES);
        }
        ExcerptAppender appender = queue.acquireAppender();
        try (DocumentContext dc = appender.writingDocument()) {
            Bytes<?> b = dc.wire().bytes();
            b.write(bytes, offset, length);
        }
        return appender.lastIndexAppended();
    }

    /// Polls one record from the channel. If a record is available, the
    /// `handler` is invoked synchronously on the calling thread with the
    /// decoded frame; the method returns true. Returns false if the
    /// tailer is at the end of the queue.
    ///
    /// Handler exceptions are thrown to the caller; the tailer position
    /// is still advanced because Chronicle's document context closes on
    /// return from this method regardless of exception state.
    ///
    /// @param handler receives decoded records
    /// @return true if a record was consumed, false otherwise
    public boolean poll(final Consumer<AdminBroadcastFrame.Decoded> handler) {
        try (DocumentContext dc = tailer.readingDocument()) {
            if (!dc.isPresent()) {
                return false;
            }
            Bytes<?> b = dc.wire().bytes();
            int remaining = (int) b.readRemaining();
            if (remaining > scratch.length) {
                throw new IllegalStateException(
                        "admin broadcast record exceeds max size: " + remaining);
            }
            b.read(scratch, 0, remaining);
            AdminBroadcastFrame.Decoded decoded = AdminBroadcastFrame.decode(
                    scratch, 0, remaining);
            handler.accept(decoded);
            return true;
        }
    }

    @Override
    public void close() {
        queue.close();
    }
}
