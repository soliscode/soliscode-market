/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.sequencer;

import java.nio.ByteBuffer;
import java.util.Objects;
import java.util.function.Consumer;

import net.openhft.chronicle.queue.ChronicleQueue;
import net.openhft.chronicle.queue.ExcerptTailer;
import net.openhft.chronicle.queue.rollcycles.LegacyRollCycles;
import net.openhft.chronicle.wire.DocumentContext;

import org.agrona.concurrent.UnsafeBuffer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.Codec;
import com.soliscode.market.api.CommandLogReplayer;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;

/// Replays sequenced command frames from the Chronicle Queue command
/// log.
///
/// Implements [CommandLogReplayer] so that `market-matching` can
/// depend on the API interface without importing `market-sequencer`.
///
/// Each frame in the log consists of an 8-byte sequence number
/// followed by the raw command payload bytes, matching the format
/// written by [SequencerLogWriter].
///
/// The replayer opens a tailer at the requested start position and
/// reads forward until the log is exhausted. It does not live-tail
/// -- once the end is reached, replay is complete.
///
/// Thread safety: NOT thread-safe. Called sequentially on the
/// matching thread during single-threaded recovery startup.
public final class SequencerLogReplayer implements CommandLogReplayer {

    private static final Logger LOG =
            LoggerFactory.getLogger(SequencerLogReplayer.class);

    private static final int MAX_PAYLOAD_SIZE = 4096;

    private final ChronicleQueue queue;
    private final Codec<MatchingCommand, MatchingEvent> codec;
    private final byte[] payloadBytes;
    private final ByteBuffer decodeBuffer;

    /// Creates a replayer for the command log at the given path.
    ///
    /// @param commandLogDir filesystem path for the Chronicle Queue
    ///     command log directory (same path used by
    ///     [SequencerLogWriter])
    /// @param codecArg the codec to decode raw payload bytes into
    ///     [MatchingCommand] instances
    public SequencerLogReplayer(
            final String commandLogDir,
            final Codec<MatchingCommand, MatchingEvent> codecArg) {
        this.queue = ChronicleQueue.singleBuilder(commandLogDir)
                .rollCycle(LegacyRollCycles.HOURLY)
                .readOnly(true)
                .build();
        this.codec = codecArg;
        this.payloadBytes = new byte[MAX_PAYLOAD_SIZE];
        this.decodeBuffer = ByteBuffer.allocate(MAX_PAYLOAD_SIZE);
    }

    @Override
    public long replay(final long startSeqNo, final ReplayCallback callback) {
        ExcerptTailer tailer = queue.createTailer();
        tailer.toStart();

        long replayed = 0;
        long skipped = 0;

        while (true) {
            try (DocumentContext dc = tailer.readingDocument()) {
                if (!dc.isPresent()) {
                    break;
                }

                var bytes = Objects.requireNonNull(dc.wire()).bytes();
                long seqNo = bytes.readLong();

                if (seqNo < startSeqNo) {
                    skipped++;
                    continue;
                }

                int remaining = (int) bytes.readRemaining();
                if (remaining > MAX_PAYLOAD_SIZE) {
                    LOG.error(
                            "Command payload too large:"
                                    + " seqNo={} size={} max={}",
                            seqNo, remaining, MAX_PAYLOAD_SIZE);
                    continue;
                }

                bytes.read(payloadBytes, 0, remaining);
                decodeBuffer.clear();
                decodeBuffer.put(payloadBytes, 0, remaining);
                decodeBuffer.flip();

                MatchingCommand command =
                        codec.decodeCommand(decodeBuffer, 0);
                callback.onCommand(seqNo, command);
                replayed++;
            }
        }

        if (skipped > 0) {
            LOG.info(
                    "Replay skipped {} entries before startSeqNo={}",
                    skipped, startSeqNo);
        }
        LOG.info("Replay complete: {} commands replayed"
                + " (startSeqNo={})", replayed, startSeqNo);
        return replayed;
    }

    /// Replays raw commands without decoding, for consumers that
    /// need the raw `SequencedCommand` frame (e.g., audit replay).
    ///
    /// @param startSeqNo the first sequence number to replay
    /// @param consumer callback for each raw command frame
    /// @return the number of commands replayed
    public long replayRaw(
            final long startSeqNo,
            final Consumer<SequencedCommand> consumer) {
        ExcerptTailer tailer = queue.createTailer();
        tailer.toStart();
        UnsafeBuffer buf = new UnsafeBuffer(payloadBytes);

        long replayed = 0;
        while (true) {
            try (DocumentContext dc = tailer.readingDocument()) {
                if (!dc.isPresent()) {
                    break;
                }
                var bytes = Objects.requireNonNull(dc.wire()).bytes();
                long seqNo = bytes.readLong();
                if (seqNo < startSeqNo) {
                    continue;
                }
                int remaining = (int) bytes.readRemaining();
                if (remaining > MAX_PAYLOAD_SIZE) {
                    continue;
                }
                bytes.read(payloadBytes, 0, remaining);
                buf.wrap(payloadBytes, 0, remaining);
                consumer.accept(new SequencedCommand(
                        seqNo, buf, remaining));
                replayed++;
            }
        }
        return replayed;
    }

    @Override
    public void close() {
        queue.close();
    }
}
