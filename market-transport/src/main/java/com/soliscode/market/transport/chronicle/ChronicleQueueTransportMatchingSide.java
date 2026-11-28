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
import net.openhft.chronicle.queue.ExcerptAppender;
import net.openhft.chronicle.queue.ExcerptTailer;
import net.openhft.chronicle.queue.rollcycles.LegacyRollCycles;
import net.openhft.chronicle.wire.DocumentContext;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.Codec;
import com.soliscode.market.api.Transport;

/// Matching-side view of a Chronicle-Queue-backed inter-JVM transport.
///
/// Mirrors [ChronicleQueueTransport] (session side) but with inverted file
/// roles — this class owns:
///
///   - an `ExcerptTailer` on `commands/` (reads inbound commands)
///   - an `ExcerptAppender` on `events/` (writes outbound events)
///
/// Implements `Transport<C, E>` with the same raw-cast inversion trick used
/// in [com.soliscode.market.transport.inprocess.InProcessTransportMatchingSide]:
/// `send(C)` is called with an `E` at the runtime call site, `poll()` returns
/// the command runtime type cast back to `E`. The compile-time type checking
/// is intentionally loose so the matching engine sees a uniform `Transport`
/// view irrespective of which side it's on.
///
/// @param <C> command runtime type (read on this side)
/// @param <E> event runtime type (written on this side)
public final class ChronicleQueueTransportMatchingSide<C, E> implements Transport<C, E> {

    private final Codec<C, E> codec;
    private final ChronicleQueue commandsQueue;
    private final ChronicleQueue eventsQueue;
    private final ExcerptTailer commandsTailer;
    private final ExcerptAppender eventsAppender;
    private final ByteBuffer encodeBuffer;
    private final ByteBuffer decodeBuffer;
    private final byte[] decodeBytes;
    private volatile boolean closed;

    /// Opens the matching-side view at `<rootDir>/commands/` (read) and
    /// `<rootDir>/events/` (write), using the default buffer size.
    ///
    /// @param rootDir the queue root directory holding the `commands` and `events` queues
    /// @param codecArg the codec used to decode commands and encode events
    public ChronicleQueueTransportMatchingSide(final Path rootDir, final Codec<C, E> codecArg) {
        this(rootDir, codecArg, ChronicleQueueTransport.DEFAULT_BUFFER_BYTES);
    }

    /// Opens the matching-side view with a custom encode/decode buffer size.
    ///
    /// @param rootDir the queue root directory holding the `commands` and `events` queues
    /// @param codecArg the codec used to decode commands and encode events
    /// @param bufferBytes the size in bytes of the encode and decode buffers
    public ChronicleQueueTransportMatchingSide(final Path rootDir, final Codec<C, E> codecArg, final int bufferBytes) {
        this.codec = codecArg;
        this.commandsQueue = ChronicleQueue.singleBuilder(rootDir.resolve("commands"))
            .rollCycle(LegacyRollCycles.DAILY)
            .build();
        this.eventsQueue = ChronicleQueue.singleBuilder(rootDir.resolve("events"))
            .rollCycle(LegacyRollCycles.DAILY)
            .build();
        this.commandsTailer = commandsQueue.createTailer();
        this.eventsAppender = eventsQueue.createAppender();
        this.encodeBuffer = ByteBuffer.allocate(bufferBytes);
        this.decodeBuffer = ByteBuffer.allocate(bufferBytes);
        this.decodeBytes = new byte[bufferBytes];
    }

    /// Matching-side "send" — encodes an event and appends to `events/`.
    /// Runtime arg is an `E` despite the `C` compile-time type (see class doc).
    @Override
    @SuppressWarnings({"unchecked", "rawtypes"})
    public boolean send(final C maybeEvent) {
        if (closed) {
            return false;
        }
        encodeBuffer.clear();
        int len = ((Codec) codec).encodeEvent(maybeEvent, encodeBuffer, 0);
        try (DocumentContext dc = eventsAppender.writingDocument()) {
            Bytes<?> bytes = Objects.requireNonNull(dc.wire()).bytes();
            bytes.write(encodeBuffer.array(), 0, len);
        }
        return true;
    }

    /// Matching-side "poll" — reads a command from `commands/`. Returns the
    /// runtime command type cast to `E` (the matching engine treats the
    /// inverted-view `E` as its inbound command type).
    @Override
    @SuppressWarnings({"unchecked", "rawtypes"})
    public @Nullable E poll() {
        if (closed) {
            return null;
        }
        try (DocumentContext dc = commandsTailer.readingDocument()) {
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
                    "Command larger than decode buffer: " + len + " > " + decodeBytes.length);
            }
            bytes.read(decodeBytes, 0, len);
            decodeBuffer.clear();
            decodeBuffer.put(decodeBytes, 0, len);
            return (E) ((Codec) codec).decodeCommand(decodeBuffer, 0);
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
