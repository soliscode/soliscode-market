/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.chronicle;

import java.nio.file.Path;
import java.util.Objects;

import net.openhft.chronicle.bytes.Bytes;
import net.openhft.chronicle.queue.ChronicleQueue;
import net.openhft.chronicle.queue.ExcerptTailer;
import net.openhft.chronicle.queue.TailerDirection;
import net.openhft.chronicle.queue.rollcycles.LegacyRollCycles;
import net.openhft.chronicle.wire.DocumentContext;

import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.RfqEventJournal;
import com.soliscode.market.api.RfqEventReader;
import com.soliscode.market.transport.codec.sbe.RfqEventCodec;

/// ADR 048 (T-0306): Topology B/C's RFQ event journal, a Chronicle queue of SBE `RfqEvent` bodies
/// (`<persistence-dir>/rfq/events`). An event's position is its Chronicle index, the same in every
/// run, so the ExecIDs derived from it are too.
///
/// T-0309: an entry can carry a best-execution record, up to [RfqEventCodec#MAX_LENGTH] bytes; the
/// writer's and each reader's buffers are that long, so a reader always reads a whole entry.
///
/// Thread safety: [#append] from one thread at a time (the RFQ engine's); each reader on one thread.
public final class ChronicleRfqEventJournal implements RfqEventJournal, AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(ChronicleRfqEventJournal.class);

    private final ChronicleQueue queue;
    private final Path queueDir;
    private final RfqEventCodec codec = new RfqEventCodec();
    private final byte[] encoded = new byte[RfqEventCodec.MAX_LENGTH];
    private final UnsafeBuffer encodeBuffer = new UnsafeBuffer(encoded);

    /// Opens (or creates) the journal.
    ///
    /// @param dir the queue's directory
    public ChronicleRfqEventJournal(final Path dir) {
        this.queueDir = dir;
        this.queue = ChronicleQueue.singleBuilder(dir).rollCycle(LegacyRollCycles.DAILY).build();
    }

    @Override
    public synchronized long append(final RfqEvent event) {
        int length = codec.encode(event, encodeBuffer, 0);
        try (DocumentContext dc = queue.acquireAppender().writingDocument()) {
            Objects.requireNonNull(dc.wire()).bytes().write(encoded, 0, length);
            return dc.index();
        }
    }

    @Override
    public RfqEventReader readerAfter(final long position) {
        ExcerptTailer tailer = queue.createTailer();
        if (position > 0 && tailer.moveToIndex(position)) {
            try (DocumentContext dc = tailer.readingDocument()) {
                // the event at `position` itself: already read
            }
        } else if (position > 0) {
            // Not a position of this journal: sending its whole history again would be worse than
            // sending nothing of the past.
            LOG.error("RFQ event journal has no event at position {}: reading from its end", position);
            tailer.toEnd();
        } else {
            tailer.toStart();
        }
        return new Reader(tailer, position, queueDir);
    }

    /// T-0307: the index of the last entry (read backwards from the end), 0 for an empty journal.
    @Override
    public long lastPosition() {
        try (ExcerptTailer tailer = queue.createTailer().direction(TailerDirection.BACKWARD).toEnd()) {
            try (DocumentContext dc = tailer.readingDocument()) {
                return dc.isPresent() ? dc.index() : 0L;
            }
        }
    }

    @Override
    public void close() {
        queue.close();
    }

    private static final class Reader implements RfqEventReader {
        private final ExcerptTailer tailer;
        private final Path dir;
        private final RfqEventCodec codec = new RfqEventCodec();
        private final byte[] read = new byte[RfqEventCodec.MAX_LENGTH];
        private final UnsafeBuffer readBuffer = new UnsafeBuffer(read);
        private long position;
        /// The thread that reads; a reader made at start-up is handed to the poller's thread.
        private @Nullable Thread owner;

        Reader(final ExcerptTailer tailerArg, final long start, final Path dirArg) {
            this.tailer = tailerArg;
            this.dir = dirArg;
            this.position = start;
        }

        @Override
        public @Nullable RfqEvent poll() {
            Thread current = Thread.currentThread();
            if (owner != current) {
                // One thread at a time (the interface's rule): Chronicle's check follows the new one.
                tailer.singleThreadedCheckReset();
                owner = current;
            }
            try (DocumentContext dc = tailer.readingDocument()) {
                if (!dc.isPresent() || dc.wire() == null) {
                    return null;
                }
                Bytes<?> bytes = dc.wire().bytes();
                int length = (int) Math.min(bytes.readRemaining(), read.length);
                bytes.read(read, 0, length);
                position = dc.index();
                try {
                    return codec.decode(readBuffer, 0);
                } catch (final IllegalStateException e) {
                    // ADR 065: an entry of another release's format is refused, never misread.
                    throw new IllegalStateException(e.getMessage() + ": move the RFQ event journal " + dir
                            + " away to start afresh", e);
                }
            }
        }

        @Override
        public long position() {
            return position;
        }

        @Override
        public void close() {
            tailer.close();
        }
    }
}
