/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.chronicle;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.Objects;
import java.util.function.Consumer;

import net.openhft.chronicle.bytes.Bytes;
import net.openhft.chronicle.queue.ChronicleQueue;
import net.openhft.chronicle.queue.ExcerptTailer;
import net.openhft.chronicle.queue.rollcycles.LegacyRollCycles;
import net.openhft.chronicle.wire.DocumentContext;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.Codec;
import com.soliscode.market.api.Transport;

/// Session-side view of a Chronicle-Queue-backed inter-JVM transport.
///
/// File layout (Phase B-1 of T-0091's transport extraction — see
/// `role-profile-decomposition.md`):
/// ```
/// <rootDir>/commands/   producer→consumer (session writes, matching reads)
/// <rootDir>/events/     consumer→producer (matching writes, session reads)
/// ```
///
/// This class is the *session* side. It owns:
///
///   - the appenders on `commands/` (one per sending thread; they write outbound commands)
///   - an `ExcerptTailer` on `events/` (reads inbound events)
///
/// The matching side is symmetric — see [ChronicleQueueTransportMatchingSide].
/// Both sides open their own `ChronicleQueue` references against the same
/// on-disk paths; the IPC is purely file-mediated.
///
/// Threading: same contract as [com.soliscode.market.transport.inprocess.InProcessTransport]:
/// `send` may be called from several threads (commands reach the queue in the order the calls
/// complete), `poll` and `drain` from one. Until T-0242 `send` used one appender, which
/// Chronicle Queue binds to the first thread that uses it: a second sending thread got a
/// `ThreadingIllegalStateException`, and its command was lost.
///
/// Backpressure: Chronicle Queue is disk-bounded, not memory-bounded. `send`
/// returns `false` only after `close()`. Operators size disks per roll cycle.
///
/// @param <C> command type flowing from session to matching
/// @param <E> event type flowing from matching to session
public final class ChronicleQueueTransport<C, E> implements Transport<C, E> {

    /// Default encoded-message buffer size. Matches the existing SBE payload
    /// envelope used by `SbeCodec`. A `BufferOverflowException` from a codec
    /// indicates this needs raising.
    public static final int DEFAULT_BUFFER_BYTES = 2048;

    private final Codec<C, E> codec;
    private final ChronicleQueue commandsQueue;
    private final ChronicleQueue eventsQueue;
    private final Object sendLock = new Object();
    private final ExcerptTailer eventsTailer;
    private final ByteBuffer encodeBuffer;
    private final ByteBuffer decodeBuffer;
    private final byte[] decodeBytes;
    private volatile boolean closed;

    /// Opens the session-side view at `<rootDir>/commands/` (write) and
    /// `<rootDir>/events/` (read), using the default buffer size.
    ///
    /// @param rootDir the queue root directory holding the `commands` and `events` queues
    /// @param codecArg the codec used to encode commands and decode events
    public ChronicleQueueTransport(final Path rootDir, final Codec<C, E> codecArg) {
        this(rootDir, codecArg, DEFAULT_BUFFER_BYTES);
    }

    /// Opens with a custom encode/decode buffer size.
    ///
    /// @param rootDir the queue root directory holding the `commands` and `events` queues
    /// @param codecArg the codec used to encode commands and decode events
    /// @param bufferBytes the size in bytes of the encode and decode buffers
    public ChronicleQueueTransport(final Path rootDir, final Codec<C, E> codecArg, final int bufferBytes) {
        this.codec = codecArg;
        this.commandsQueue = ChronicleQueue.singleBuilder(rootDir.resolve("commands"))
            .rollCycle(LegacyRollCycles.DAILY)
            .build();
        this.eventsQueue = ChronicleQueue.singleBuilder(rootDir.resolve("events"))
            .rollCycle(LegacyRollCycles.DAILY)
            .build();
        this.eventsTailer = eventsQueue.createTailer();
        this.encodeBuffer = ByteBuffer.allocate(bufferBytes);
        this.decodeBuffer = ByteBuffer.allocate(bufferBytes);
        this.decodeBytes = new byte[bufferBytes];
    }

    @Override
    public boolean send(final C command) {
        if (closed) {
            return false;
        }
        // T-0242: several threads of the session process send (the order-entry poller, the
        // good-till-date monitor, the outbound-event poller for an expiry at the close). A
        // Chronicle appender belongs to one thread, so each sending thread uses its own
        // (`acquireAppender` is per thread; the queue's write lock orders the appends), and the
        // shared encode buffer is used under this lock.
        synchronized (sendLock) {
            encodeBuffer.clear();
            int len = codec.encode(command, encodeBuffer, 0);
            try (DocumentContext dc = commandsQueue.acquireAppender().writingDocument()) {
                Bytes<?> bytes = Objects.requireNonNull(dc.wire()).bytes();
                bytes.write(encodeBuffer.array(), 0, len);
            }
        }
        return true;
    }

    @Override
    public @Nullable E poll() {
        if (closed) {
            return null;
        }
        try (DocumentContext dc = eventsTailer.readingDocument()) {
            Bytes<?> bytes = ChronicleReads.entry(dc);
            if (bytes == null) {
                return null;
            }
            int len = (int) bytes.readRemaining();
            if (len == 0) {
                return null;
            }
            if (len > decodeBytes.length) {
                throw new IllegalStateException(
                    "Event larger than decode buffer: " + len + " > " + decodeBytes.length);
            }
            bytes.read(decodeBytes, 0, len);
            decodeBuffer.clear();
            decodeBuffer.put(decodeBytes, 0, len);
            return codec.decode(decodeBuffer, 0);
        }
    }

    @Override
    public int drain(final Consumer<E> handler, final int limit) {
        if (closed) {
            return 0;
        }
        int count = 0;
        while (count < limit) {
            E event = poll();
            if (event == null) {
                break;
            }
            handler.accept(event);
            count++;
        }
        return count;
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        commandsQueue.close();
        eventsQueue.close();
    }
}
