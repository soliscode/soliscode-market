/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.admin;

import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

import net.openhft.chronicle.bytes.Bytes;
import net.openhft.chronicle.queue.ChronicleQueue;
import net.openhft.chronicle.queue.ExcerptAppender;
import net.openhft.chronicle.queue.ExcerptTailer;
import net.openhft.chronicle.queue.rollcycles.LegacyRollCycles;
import net.openhft.chronicle.wire.DocumentContext;

import io.aeron.Aeron;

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
///
/// T-0092: across hosts (Topology C and D) the channel runs over Aeron instead
/// ([#aeronWriter], [#aeronReader]; see [AeronAdminBroadcast]), with the same
/// guarantee to a reader: every record of the writer's history, once, in order.
public final class AdminBroadcastChannel implements AutoCloseable {

    /// The channel's medium: a Chronicle queue, or Aeron (T-0092).
    interface Backend extends AutoCloseable {
        long publish(byte[] bytes, int offset, int length);

        boolean poll(Consumer<AdminBroadcastFrame.Decoded> handler);

        @Override
        void close();
    }

    private final Backend backend;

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
        this(new ChronicleBackend(path, tailFromStart));
    }

    private AdminBroadcastChannel(final Backend backendArg) {
        this.backend = backendArg;
    }

    /// T-0092 — the writing end over Aeron (the `admin-active` process): publishes on `broadcast`,
    /// answers replay requests on `requests`.
    ///
    /// @param aeron a connected Aeron client
    /// @param broadcast the broadcast channel URI
    /// @param broadcastStreamId its stream
    /// @param destinations the readers' endpoints, where `broadcast` is a manual multi-destination
    ///        channel (`aeron:udp?control-mode=manual`); empty otherwise
    /// @param requests the replay-request channel URI
    /// @param requestStreamId its stream
    /// @param sendTimeoutMillis how long a record waits for back-pressure to clear
    /// @return the channel
    public static AdminBroadcastChannel aeronWriter(final Aeron aeron, final String broadcast,
            final int broadcastStreamId, final List<String> destinations, final String requests,
            final int requestStreamId, final long sendTimeoutMillis) {
        return new AdminBroadcastChannel(new AeronAdminBroadcast.Writer(aeron, broadcast, broadcastStreamId,
                destinations, requests, requestStreamId, sendTimeoutMillis));
    }

    /// T-0092 — a reading end over Aeron (every other role process): subscribes to `broadcast`,
    /// asks for the writer's history on `requests`.
    ///
    /// @param aeron a connected Aeron client
    /// @param broadcast the broadcast channel URI (this reader's, where it is multi-destination)
    /// @param broadcastStreamId its stream
    /// @param requests the replay-request channel URI
    /// @param requestStreamId its stream
    /// @return the channel
    public static AdminBroadcastChannel aeronReader(final Aeron aeron, final String broadcast,
            final int broadcastStreamId, final String requests, final int requestStreamId) {
        return new AdminBroadcastChannel(new AeronAdminBroadcast.Reader(aeron, broadcast, broadcastStreamId,
                requests, requestStreamId));
    }

    /// Publishes one record to the channel. The bytes are copied; the caller's buffer may be
    /// reused after return. Thread-safe.
    ///
    /// @param bytes the encoded record bytes (via `AdminBroadcastFrame.encode`)
    /// @param offset start offset in `bytes`
    /// @param length record length
    /// @return the index of the record (opaque monotonic)
    public long publish(final byte[] bytes, final int offset, final int length) {
        if (length > AdminBroadcastFrame.MAX_RECORD_BYTES) {
            throw new IllegalArgumentException("record too large: " + length + " > "
                            + AdminBroadcastFrame.MAX_RECORD_BYTES);
        }
        return backend.publish(bytes, offset, length);
    }

    /// Polls one record from the channel. If a record is available, the
    /// `handler` is invoked synchronously on the calling thread with the
    /// decoded frame; the method returns true. Returns false if there is
    /// nothing to read.
    ///
    /// Handler exceptions are thrown to the caller; the record is still
    /// consumed.
    ///
    /// @param handler receives decoded records
    /// @return true if a record was consumed, false otherwise
    public boolean poll(final Consumer<AdminBroadcastFrame.Decoded> handler) {
        return backend.poll(handler);
    }

    @Override
    public void close() {
        backend.close();
    }

    /// The Chronicle queue medium.
    private static final class ChronicleBackend implements Backend {

        private final ChronicleQueue queue;
        private final ExcerptTailer tailer;
        private final byte[] scratch = new byte[AdminBroadcastFrame.MAX_RECORD_BYTES];

        ChronicleBackend(final String path, final boolean tailFromStart) {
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

        // acquireAppender() returns a thread-local appender, so several threads may publish.
        @Override
        public long publish(final byte[] bytes, final int offset, final int length) {
            ExcerptAppender appender = queue.acquireAppender();
            try (DocumentContext dc = appender.writingDocument()) {
                Bytes<?> b = Objects.requireNonNull(dc.wire()).bytes();
                b.write(bytes, offset, length);
            }
            return appender.lastIndexAppended();
        }

        @Override
        public boolean poll(final Consumer<AdminBroadcastFrame.Decoded> handler) {
            try (DocumentContext dc = tailer.readingDocument()) {
                if (!dc.isPresent()) {
                    return false;
                }
                Bytes<?> b = Objects.requireNonNull(dc.wire()).bytes();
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
}
