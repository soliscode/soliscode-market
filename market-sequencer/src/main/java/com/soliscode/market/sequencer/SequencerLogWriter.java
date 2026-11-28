/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.sequencer;

import java.util.Objects;

import net.openhft.chronicle.bytes.Bytes;
import net.openhft.chronicle.queue.ChronicleQueue;
import net.openhft.chronicle.queue.ExcerptAppender;
import net.openhft.chronicle.queue.rollcycles.LegacyRollCycles;
import net.openhft.chronicle.wire.DocumentContext;

import org.agrona.DirectBuffer;

/// Writes `SequencedCommand` frames to a Chronicle Queue log.
///
/// Each frame consists of an 8-byte sequence number header followed by the original command
/// payload bytes (copied verbatim). The writer never reads or interprets the payload.
///
/// Frame layout:
/// ```
/// +------------------+------------------------------------+
/// | Sequence Number  | Original Payload (verbatim bytes)  |
/// | int64 (8 bytes)  | N bytes                            |
/// +------------------+------------------------------------+
/// ```
///
///
/// Thread safety: NOT thread-safe. Called exclusively by [SequencerProcessor].
public final class SequencerLogWriter implements AutoCloseable {

    private final ChronicleQueue queue;
    private final ExcerptAppender appender;

    /// Creates a writer that appends to the Chronicle Queue at the given path.
    ///
    /// @param logPath filesystem path for the Chronicle Queue log directory
    public SequencerLogWriter(final String logPath) {
        this.queue = ChronicleQueue.singleBuilder(logPath)
                .rollCycle(LegacyRollCycles.HOURLY)
                .build();
        this.appender = queue.createAppender();
    }

    /// Appends a `SequencedCommand` frame to the log.
    ///
    /// @param sequenceNumber the assigned monotonic sequence number
    /// @param payload        the raw command bytes as an Agrona [DirectBuffer] (not inspected)
    /// @param payloadLength  number of bytes to copy from `payload` starting at offset 0
    public void append(final long sequenceNumber, final DirectBuffer payload, final int payloadLength) {
        try (DocumentContext dc = appender.writingDocument()) {
            Bytes<?> bytes = Objects.requireNonNull(dc.wire()).bytes();
            bytes.writeLong(sequenceNumber);
            bytes.write(payload.byteArray(), 0, payloadLength);
        }
    }

    /// Forces any buffered data to be written. Called on graceful shutdown.
    /// Chronicle Queue memory-maps the log; this ensures OS page cache is flushed.
    public void flush() {
        appender.pretouch();
    }

    /// Returns the Chronicle Queue index of the last appended entry.
    /// Used by snapshot coordination to determine safe log-trim positions.
    ///
    /// @return the Chronicle Queue index of the last appended entry
    public long lastIndex() {
        return appender.lastIndexAppended();
    }

    @Override
    public void close() {
        try (queue) {
            flush();
        }
    }
}
