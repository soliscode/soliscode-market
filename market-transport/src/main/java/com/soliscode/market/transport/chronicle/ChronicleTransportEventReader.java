/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.chronicle;

import java.nio.ByteBuffer;
import java.nio.file.Path;

import net.openhft.chronicle.bytes.Bytes;
import net.openhft.chronicle.queue.ChronicleQueue;
import net.openhft.chronicle.queue.ExcerptTailer;
import net.openhft.chronicle.queue.rollcycles.LegacyRollCycles;
import net.openhft.chronicle.wire.DocumentContext;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.Codec;
import com.soliscode.market.api.EventLogTailer;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;


/// T-0307 (ADR 049): a read-only reader of the matching transport's events queue
/// (`<transport-root>/matching/events`, [ChronicleQueueTransport]), for a process that is not the
/// transport's session side: the orchestrated audit role of Topology B, which records every
/// execution from it with a durable position. It reads what matching wrote, after a position, and
/// never writes; a reader that falls behind makes nothing wait.
///
/// Thread safety: one thread.
public final class ChronicleTransportEventReader implements EventLogTailer {

    private static final Logger LOG = LoggerFactory.getLogger(ChronicleTransportEventReader.class);
    private static final int BUFFER_BYTES = 64 * 1024;

    private final ChronicleQueue queue;
    private final ExcerptTailer tailer;
    private final Codec<MatchingCommand, MatchingEvent> codec;
    private final byte[] bytes = new byte[BUFFER_BYTES];
    private final ByteBuffer buffer = ByteBuffer.allocate(BUFFER_BYTES);
    private long position;

    /// Opens the reader.
    ///
    /// @param eventsDir the events queue's directory (`<transport-root>/matching/events`)
    /// @param codecArg the transport's codec
    /// @param after the position to read after; 0 for the start
    public ChronicleTransportEventReader(final Path eventsDir, final Codec<MatchingCommand, MatchingEvent> codecArg,
                                         final long after) {
        this.codec = codecArg;
        this.queue = ChronicleQueue.singleBuilder(eventsDir).rollCycle(LegacyRollCycles.DAILY).readOnly(true).build();
        this.tailer = queue.createTailer();
        this.position = after;
        if (after <= 0L) {
            tailer.toStart();
        } else if (tailer.moveToIndex(after)) {
            // Past the one already read.
            try (DocumentContext dc = tailer.readingDocument()) {
                dc.isPresent();
            }
        } else {
            LOG.error("Matching events queue {}: position {} not found; reading from its end", eventsDir, after);
            tailer.toEnd();
        }
    }

    @Override
    public @Nullable MatchingEvent poll() {
        try (DocumentContext dc = tailer.readingDocument()) {
            Bytes<?> in = ChronicleReads.entry(dc);
            if (in == null) {
                return null;
            }
            int length = (int) Math.min(in.readRemaining(), bytes.length);
            if (length == 0) {
                return null;
            }
            in.read(bytes, 0, length);
            position = dc.index();
            buffer.clear();
            buffer.put(bytes, 0, length);
            return codec.decode(buffer, 0);
        }
    }

    @Override
    public long currentPosition() {
        return position;
    }

    @Override
    public void close() {
        tailer.close();
        queue.close();
    }
}
