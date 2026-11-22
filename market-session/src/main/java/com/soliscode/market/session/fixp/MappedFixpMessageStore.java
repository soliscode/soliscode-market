/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

import org.agrona.IoUtil;
import org.agrona.concurrent.UnsafeBuffer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// Topologies B and C's [FixpMessageStore] (Feature 042 design §3.4, RTX-6): the ring in one
/// memory-mapped file per FIXP session ([FixpFiles#store]), the header, the index and the data one
/// after the other. Writes cost no system call; the operating system keeps the pages when the
/// process stops, the durability of the venue's Chronicle logs (ADR 005).
///
/// A file is created with the geometry it is opened with, and reopened with its own: a retention
/// changed since takes effect for the FIXP session negotiated next.
///
/// Thread safety: none (see [FixpMessageStore]).
public final class MappedFixpMessageStore extends RingFixpMessageStore {

    private static final Logger LOG = LoggerFactory.getLogger(MappedFixpMessageStore.class);

    private final Path file;
    private final MappedByteBuffer[] maps;
    private boolean closed;

    private MappedFixpMessageStore(final String labelArg, final FixpEvictionListener evictionListenerArg,
            final Path fileArg, final MappedByteBuffer[] mapsArg) {
        super(labelArg, evictionListenerArg, new UnsafeBuffer(mapsArg[0]), new UnsafeBuffer(mapsArg[1]),
                new UnsafeBuffer(mapsArg[2]));
        this.file = fileArg;
        this.maps = mapsArg;
    }

    /// Opens a FIXP session's store, creating it if the file is absent or empty. A failed open leaves
    /// nothing mapped.
    ///
    /// @param label the configured session's name, for the log
    /// @param evictionListener told of each message evicted unwritten
    /// @param file the file
    /// @param geometry the size of a store created
    /// @param sessionIdHigh the FIXP session id's high 64 bits
    /// @param sessionIdLow the FIXP session id's low 64 bits
    /// @return the store
    /// @throws IllegalStateException if the file is not a store of this version, or is another FIXP
    ///     session's
    /// @throws UncheckedIOException if the file cannot be opened or mapped
    public static MappedFixpMessageStore open(final String label, final FixpEvictionListener evictionListener,
            final Path file, final Geometry geometry, final long sessionIdHigh, final long sessionIdLow) {
        MappedByteBuffer[] maps = new MappedByteBuffer[3];
        try {
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            try (FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.READ,
                    StandardOpenOption.WRITE)) {
                maps[0] = channel.map(FileChannel.MapMode.READ_WRITE, 0, HEADER_LENGTH);
                UnsafeBuffer header = new UnsafeBuffer(maps[0]);
                if (header.getInt(MAGIC_OFFSET) == 0) {
                    format(header, geometry, sessionIdHigh, sessionIdLow);
                    LOG.info("FIXP {}: store {} created for {} messages and {} bytes", label, file,
                            geometry.indexCapacity(), geometry.dataCapacity());
                } else {
                    check(header, file, sessionIdHigh, sessionIdLow);
                }
                long indexBytes = header.getLong(INDEX_CAPACITY_OFFSET) * Long.BYTES;
                maps[1] = channel.map(FileChannel.MapMode.READ_WRITE, HEADER_LENGTH, indexBytes);
                maps[2] = channel.map(FileChannel.MapMode.READ_WRITE, HEADER_LENGTH + indexBytes,
                        header.getLong(DATA_CAPACITY_OFFSET));
                return new MappedFixpMessageStore(label, evictionListener, file, maps);
            }
        } catch (final IOException e) {
            unmap(maps);
            throw new UncheckedIOException("FIXP " + label + ": cannot open the store " + file, e);
        } catch (final RuntimeException e) {
            unmap(maps);
            throw e;
        }
    }

    private static void check(final UnsafeBuffer header, final Path file, final long sessionIdHigh,
            final long sessionIdLow) {
        if (header.getInt(MAGIC_OFFSET) != MAGIC || header.getInt(VERSION_OFFSET) != VERSION) {
            throw new IllegalStateException("FIXP store " + file + " is not a store of version " + VERSION);
        }
        if (header.getLong(SESSION_ID_HIGH_OFFSET) != sessionIdHigh
                || header.getLong(SESSION_ID_LOW_OFFSET) != sessionIdLow) {
            throw new IllegalStateException("FIXP store " + file + " belongs to another FIXP session");
        }
    }

    private static void unmap(final MappedByteBuffer[] maps) {
        for (final MappedByteBuffer map : maps) {
            if (map != null) {
                IoUtil.unmap(map);
            }
        }
    }

    /// Returns the store's file.
    ///
    /// @return the file
    public Path file() {
        return file;
    }

    /// Forces the file's pages to disk and unmaps it, even if forcing fails. The store is not used
    /// after (a call throws); a second close changes nothing.
    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        detach();
        try {
            for (final MappedByteBuffer map : maps) {
                map.force();
            }
        } finally {
            unmap(maps);
        }
        LOG.debug("FIXP {}: store {} closed", label(), file);
    }
}
