/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// ADR 045 — The session layer's two positions in matching's event journal, in a small
/// memory-mapped file next to the event log:
///
/// - **reported**: the last event the outbound-event poller has routed (reported to its
///   participant, or applied), written after each event without `fsync`. A process that crashes
///   loses nothing; the operating system keeps the page.
/// - **rebuild-from**: where the order contexts' fill state is rebuilt from at start-up (the
///   watermark of before ADR 045).
///
/// At start-up the session layer re-applies the events after rebuild-from, up to reported,
/// without sending; then the poller reports the events after reported. A file that is absent (the
/// first start, or the first after ADR 045) starts reported at the journal's tail, so nothing
/// already reported before is reported again.
///
/// Thread safety: [#reported(long)] on the poller thread; the rest at start-up.
public final class SessionJournalPosition implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(SessionJournalPosition.class);
    private static final VarHandle LONGS =
            MethodHandles.byteBufferViewVarHandle(long[].class, ByteOrder.nativeOrder());
    private static final int SIZE = 2 * Long.BYTES;
    private static final int REBUILD_FROM = 0;
    private static final int REPORTED = Long.BYTES;

    private final FileChannel channel;
    private final MappedByteBuffer map;
    private final boolean fresh;

    private SessionJournalPosition(final FileChannel channelArg, final MappedByteBuffer mapArg,
            final boolean freshArg) {
        this.channel = channelArg;
        this.map = mapArg;
        this.fresh = freshArg;
    }

    /// Opens the positions file, creating it if absent.
    ///
    /// @param file the file
    /// @return the positions
    public static SessionJournalPosition open(final Path file) {
        try {
            boolean fresh = !Files.exists(file) || Files.size(file) < SIZE;
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.READ,
                    StandardOpenOption.WRITE);
            MappedByteBuffer map = channel.map(FileChannel.MapMode.READ_WRITE, 0, SIZE);
            return new SessionJournalPosition(channel, map, fresh);
        } catch (final IOException e) {
            throw new UncheckedIOException("cannot open the session's journal positions " + file, e);
        }
    }

    /// Whether the file was absent (or short) when it was opened: its positions are not yet set.
    ///
    /// @return whether it is new
    public boolean fresh() {
        return fresh;
    }

    /// Sets the positions of a new file: reported at the journal's tail, rebuild-from as given.
    ///
    /// @param rebuildFrom where the fill state is rebuilt from (the old watermark, or 0)
    /// @param tail the journal's tail
    public void initialise(final long rebuildFrom, final long tail) {
        LOG.info("Session journal positions set: rebuild-from {}, reported {} (the journal's tail)", rebuildFrom,
                tail);
        rebuildFrom(rebuildFrom);
        reported(tail);
    }

    /// The last event routed.
    ///
    /// @return the position
    public long reported() {
        return (long) LONGS.getVolatile(map, REPORTED);
    }

    /// Records the last event routed.
    ///
    /// @param position the position
    public void reported(final long position) {
        LONGS.setRelease(map, REPORTED, position);
    }

    /// Where the fill state is rebuilt from.
    ///
    /// @return the position
    public long rebuildFrom() {
        return (long) LONGS.getVolatile(map, REBUILD_FROM);
    }

    /// Records where the fill state is rebuilt from.
    ///
    /// @param position the position
    public void rebuildFrom(final long position) {
        LONGS.setRelease(map, REBUILD_FROM, position);
    }

    /// T-0617 (ADR 067, section 2): writes the file's pages to the disk now, so that what was written before
    /// survives a crash of the machine before what is written after it.
    public void force() {
        map.force();
    }

    @Override
    public void close() {
        try {
            map.force();
            channel.close();
        } catch (final IOException e) {
            LOG.warn("Session journal positions not closed cleanly", e);
        }
    }
}
