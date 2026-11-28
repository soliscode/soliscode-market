/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

import java.nio.file.Path;
import java.util.Objects;

import net.openhft.chronicle.bytes.Bytes;
import net.openhft.chronicle.queue.ChronicleQueue;
import net.openhft.chronicle.queue.ExcerptAppender;
import net.openhft.chronicle.queue.ExcerptTailer;
import net.openhft.chronicle.queue.RollCycle;
import net.openhft.chronicle.wire.DocumentContext;
import net.openhft.chronicle.wire.Wire;

/// Topology B `RelayChannel` over a `SingleChronicleQueue`. Each
/// `publishFrame` call writes one excerpt containing the 17-byte frame
/// header followed by the frame body; each `pollFrame` call reads one
/// excerpt, deframes it, and invokes the handler inline.
///
/// Frame header (17 bytes): `[frameType:1 | instrumentId:4 | seq:8 |
/// bodyLength:4 | body:N]`. Chronicle's `Bytes` API is used for both the
/// header and body — internally consistent byte order; the relay channel
/// is not cross-compatible with other readers on the same queue.
///
/// Thread safety: a single `ChronicleRelayChannel` instance drives one
/// appender (primary-side writer thread) and one tailer (relay-side poll
/// thread). Multiple relay processes may open independent tailers over the
/// same queue path by instantiating separate `ChronicleRelayChannel`
/// instances — Chronicle Queue natively supports multi-reader fan-out.
///
/// Buffer allocation: a scratch `byte[]` is pre-allocated at construction
/// sized to `maxBodyBytes`. `pollFrame` reuses it for each read. The
/// handler MUST finish reading before the next `pollFrame` call —
/// typically handlers hand bytes off to downstream code synchronously, so
/// this is the natural pattern.
public final class ChronicleRelayChannel implements RelayChannel {

    /// Frame-header size in bytes (Feature 026 Phase C decision).
    public static final int FRAME_HEADER_BYTES = 17;

    private final ChronicleQueue queue;
    private final ExcerptAppender appender;
    private final ExcerptTailer tailer;
    private final byte[] readBuffer;

    /// Opens (or creates) the queue directory and positions a fresh tailer
    /// at the current end — `pollFrame` will return `false` until new
    /// excerpts are written after construction. Use
    /// `ChronicleRelayChannel(Path, RollCycle, int, int, boolean)` with
    /// `tailFromStart=true` if the tailer must replay frames written
    /// before construction.
    ///
    /// @param path filesystem path to the queue directory (created if absent)
    /// @param rollCycle queue roll cycle
    /// @param sourceId source identifier baked into the queue
    /// @param maxBodyBytes maximum frame-body size the `pollFrame` scratch
    ///                     buffer can hold — frames with larger bodies
    ///                     raise `IllegalStateException`
    public ChronicleRelayChannel(final Path path, final RollCycle rollCycle, final int sourceId,
                                 final int maxBodyBytes) {
        this(path, rollCycle, sourceId, maxBodyBytes, /*tailFromStart=*/false);
    }

    /// Opens (or creates) the queue directory with explicit tailer
    /// positioning. When `tailFromStart=true` the tailer is positioned at
    /// the start of the queue — useful when a relay process is started
    /// after the primary has already written frames.
    ///
    /// @param path filesystem path to the queue directory
    /// @param rollCycle queue roll cycle
    /// @param sourceId source identifier
    /// @param maxBodyBytes maximum frame-body size
    /// @param tailFromStart whether to position the tailer at the start
    public ChronicleRelayChannel(final Path path, final RollCycle rollCycle, final int sourceId,
                                 final int maxBodyBytes, final boolean tailFromStart) {
        if (maxBodyBytes <= 0) {
            throw new IllegalArgumentException(
                    "maxBodyBytes must be positive: " + maxBodyBytes);
        }
        this.queue = ChronicleQueue.singleBuilder(path)
                .rollCycle(rollCycle)
                .sourceId(sourceId)
                .build();
        this.appender = queue.acquireAppender();
        this.tailer = queue.createTailer();
        if (tailFromStart) {
            tailer.toStart();
        } else {
            tailer.toEnd();
        }
        this.readBuffer = new byte[maxBodyBytes];
    }

    /// Primary-side write path.
    @Override
    public boolean publishFrame(final byte frameType, final int instrumentId, final long seq,
                                final byte[] body, final int offset, final int length) {
        if (length < 0 || offset < 0 || offset + length > body.length) {
            throw new IllegalArgumentException(
                    "invalid body range: offset=" + offset
                    + " length=" + length + " body.length=" + body.length);
        }
        try (DocumentContext dc = appender.writingDocument()) {
            Bytes<?> bytes = Objects.requireNonNull(dc.wire()).bytes();
            bytes.writeByte(frameType);
            bytes.writeInt(instrumentId);
            bytes.writeLong(seq);
            bytes.writeInt(length);
            if (length > 0) {
                bytes.write(body, offset, length);
            }
        }
        return true;
    }

    /// Relay-side read path — single-threaded poll from one tailer.
    @Override
    public boolean pollFrame(final RelayFrameHandler handler) {
        try (DocumentContext dc = tailer.readingDocument()) {
            return deliver(dc, handler);
        }
    }

    /// Decodes the frame in the document being read, if there is one, and hands it to `handler`.
    private boolean deliver(final DocumentContext dc, final RelayFrameHandler handler) {
        if (!dc.isPresent()) {
            return false;
        }
        Wire wire = dc.wire();
        if (wire == null) {
            return false;
        }
        Bytes<?> bytes = wire.bytes();
        if (bytes.readRemaining() < FRAME_HEADER_BYTES) {
            return false;
        }
        byte frameType = bytes.readByte();
        int instrumentId = bytes.readInt();
        long seq = bytes.readLong();
        int length = bytes.readInt();
        if (length < 0 || length > readBuffer.length) {
            throw new IllegalStateException(
                    "frame body length " + length
                    + " exceeds scratch buffer capacity "
                    + readBuffer.length);
        }
        if (length > 0) {
            bytes.read(readBuffer, 0, length);
        }
        handler.onFrame(frameType, instrumentId, seq, readBuffer, 0, length);
        return true;
    }

    /// Back-compat `publish` — routes through `publishFrame` as a
    /// `MATCHING_EVENT` frame with `seq=0`. Retained so pre-T-0110
    /// callers (Feature 006 DUMP path) work unchanged.
    @Override
    public boolean publish(final int instrumentId, final byte[] body, final int offset, final int length) {
        return publishFrame(RelayFrameType.MATCHING_EVENT.value(), instrumentId,
                /*seq=*/0L, body, offset, length);
    }

    /// Back-compat `poll` — routes through `pollFrame`, discarding the
    /// frame-type byte and seq. `MATCHING_EVENT` and `DUMP_*` frames both
    /// surface here with their handler seeing only instrumentId + body.
    @Override
    public boolean poll(final RelayMessageHandler handler) {
        return pollFrame((frameType, instrumentId, seq, body, offset, length) ->
                handler.onMessage(instrumentId, body, offset, length));
    }

    /// Closes the underlying Chronicle Queue, releasing file handles.
    @Override
    public void close() {
        queue.close();
    }
}
