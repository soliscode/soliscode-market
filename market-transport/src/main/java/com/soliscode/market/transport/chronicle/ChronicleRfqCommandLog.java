/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.chronicle;

import java.nio.file.Path;
import java.util.Objects;
import java.util.function.Consumer;

import net.openhft.chronicle.bytes.Bytes;
import net.openhft.chronicle.queue.ChronicleQueue;
import net.openhft.chronicle.queue.ExcerptTailer;
import net.openhft.chronicle.queue.TailerDirection;
import net.openhft.chronicle.queue.rollcycles.LegacyRollCycles;
import net.openhft.chronicle.wire.DocumentContext;

import org.agrona.ExpandableArrayBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqCommandLog;
import com.soliscode.market.transport.codec.sbe.RfqCommandCodec;

/// ADR 048 (T-0306): Topology B/C's RFQ command log, a Chronicle queue of SBE `RfqCommand` bodies
/// with each command's number and venue time (`<persistence-dir>/rfq/commands`). The RFQ engine
/// appends each command before applying it.
///
/// T-0311: an entry's length varies with the dealer firms a QuoteRequest names; each is read by its
/// own length, so an entry written under schema version 9 (the block alone) reads as naming none.
///
/// Thread safety: [#append] from the RFQ engine's thread; [#lastSeqNo], [#lastTimestampMs] and [#read]
/// at start-up.
public final class ChronicleRfqCommandLog implements RfqCommandLog, AutoCloseable {

    private final ChronicleQueue queue;
    private final RfqCommandCodec codec = new RfqCommandCodec();
    /// Grows to the longest command appended so far, then no longer allocates.
    private final ExpandableArrayBuffer encodeBuffer = new ExpandableArrayBuffer(RfqCommandCodec.length(0));

    /// Opens (or creates) the log.
    ///
    /// @param dir the queue's directory
    public ChronicleRfqCommandLog(final Path dir) {
        this.queue = ChronicleQueue.singleBuilder(dir).rollCycle(LegacyRollCycles.DAILY).build();
    }

    @Override
    public synchronized void append(final long seqNo, final long timestampMs, final RfqCommand command) {
        int length = codec.encode(command, seqNo, timestampMs, encodeBuffer, 0);
        try (DocumentContext dc = queue.acquireAppender().writingDocument()) {
            Objects.requireNonNull(dc.wire()).bytes().write(encodeBuffer.byteArray(), 0, length);
        }
    }

    @Override
    public long lastSeqNo() {
        try (ExcerptTailer back = queue.createTailer().direction(TailerDirection.BACKWARD).toEnd()) {
            RfqCommandCodec.Logged last = next(back);
            return last != null ? last.seqNo() : 0L;
        }
    }

    /// T-0309: the venue time of the last command (read backwards from the end), 0 for an empty log.
    @Override
    public long lastTimestampMs() {
        try (ExcerptTailer back = queue.createTailer().direction(TailerDirection.BACKWARD).toEnd()) {
            RfqCommandCodec.Logged last = next(back);
            return last != null ? last.timestampMs() : 0L;
        }
    }

    @Override
    public void scan(final RfqCommandLog.Visitor visitor) {
        try (ExcerptTailer tailer = queue.createTailer()) {
            RfqCommandCodec.Logged command;
            while ((command = next(tailer)) != null) {
                if (!visitor.visit(command.seqNo(), command)) {
                    return;
                }
            }
        }
    }

    /// Reads the log from its start; for tests and tools.
    ///
    /// @param visitor called with each command, in order
    public void read(final Consumer<RfqCommandCodec.Logged> visitor) {
        try (ExcerptTailer tailer = queue.createTailer()) {
            RfqCommandCodec.Logged command;
            while ((command = next(tailer)) != null) {
                visitor.accept(command);
            }
        }
    }

    private RfqCommandCodec.@Nullable Logged next(final ExcerptTailer tailer) {
        try (DocumentContext dc = tailer.readingDocument()) {
            if (!dc.isPresent() || dc.wire() == null) {
                return null;
            }
            Bytes<?> bytes = dc.wire().bytes();
            int length = (int) bytes.readRemaining();
            // A zeroed buffer at least a block long, so a short or version 9 entry reads safely.
            byte[] read = new byte[Math.max(length, RfqCommandCodec.BLOCK_LENGTH)];
            bytes.read(read, 0, length);
            return codec.decode(new UnsafeBuffer(read), 0, length);
        }
    }

    @Override
    public void close() {
        queue.close();
    }
}
