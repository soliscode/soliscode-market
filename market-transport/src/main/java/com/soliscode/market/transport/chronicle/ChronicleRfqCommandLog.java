package com.soliscode.market.transport.chronicle;

import java.nio.file.Path;
import java.util.function.Consumer;

import net.openhft.chronicle.bytes.Bytes;
import net.openhft.chronicle.queue.ChronicleQueue;
import net.openhft.chronicle.queue.ExcerptTailer;
import net.openhft.chronicle.queue.TailerDirection;
import net.openhft.chronicle.queue.rollcycles.LegacyRollCycles;
import net.openhft.chronicle.wire.DocumentContext;

import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqCommandLog;
import com.soliscode.market.transport.codec.sbe.RfqCommandCodec;

/// ADR 048 (T-0306): Topology B/C's RFQ command log, a Chronicle queue of SBE `RfqCommand` bodies
/// with each command's number and venue time (`<persistence-dir>/rfq/commands`). The RFQ engine
/// appends each command before applying it.
///
/// Thread safety: [#append] from the RFQ engine's thread; [#lastSeqNo] and [#read] at start-up.
public final class ChronicleRfqCommandLog implements RfqCommandLog, AutoCloseable {

    private final ChronicleQueue queue;
    private final RfqCommandCodec codec = new RfqCommandCodec();
    private final byte[] encoded = new byte[RfqCommandCodec.LENGTH];
    private final UnsafeBuffer encodeBuffer = new UnsafeBuffer(encoded);

    /// Opens (or creates) the log.
    ///
    /// @param dir the queue's directory
    public ChronicleRfqCommandLog(final Path dir) {
        this.queue = ChronicleQueue.singleBuilder(dir).rollCycle(LegacyRollCycles.DAILY).build();
    }

    @Override
    public synchronized void append(final long seqNo, final long timestampMs, final RfqCommand command) {
        codec.encode(command, seqNo, timestampMs, encodeBuffer, 0);
        try (DocumentContext dc = queue.acquireAppender().writingDocument()) {
            dc.wire().bytes().write(encoded, 0, RfqCommandCodec.LENGTH);
        }
    }

    @Override
    public long lastSeqNo() {
        try (ExcerptTailer back = queue.createTailer().direction(TailerDirection.BACKWARD).toEnd()) {
            RfqCommandCodec.Logged last = next(back);
            return last != null ? last.seqNo() : 0L;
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
            byte[] read = new byte[RfqCommandCodec.LENGTH];
            bytes.read(read, 0, (int) Math.min(bytes.readRemaining(), read.length));
            return codec.decode(new UnsafeBuffer(read), 0);
        }
    }

    @Override
    public void close() {
        queue.close();
    }
}
