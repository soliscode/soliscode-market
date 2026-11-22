/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.sequencer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// Reads/writes the last-assigned sequence number to a small metadata file.
///
/// The file contains a single 8-byte long value. Read on startup to determine the starting
/// sequence number. Written on graceful shutdown.
///
/// On crash recovery, the authoritative sequence number is derived from the Chronicle Queue log
/// tail. This file is an optimization to avoid scanning the entire log on a clean restart.
///
/// Thread safety: NOT thread-safe. Accessed only during startup and shutdown by the sequencer
/// thread.
public final class SequenceNumberStore {

    private static final Logger LOG = LoggerFactory.getLogger(SequenceNumberStore.class);

    private final Path metadataPath;

    /// Creates a store backed by the given metadata file.
    ///
    /// @param metadataPathArg path to the sequence number metadata file
    public SequenceNumberStore(final Path metadataPathArg) {
        this.metadataPath = metadataPathArg;
    }

    /// Reads the last-assigned sequence number.
    ///
    /// @return the last sequence number, or `0` if the file does not exist (fresh start)
    public long read() {
        if (!Files.exists(metadataPath)) {
            LOG.info("Sequence number metadata not found at {} — starting from 0", metadataPath);
            return 0L;
        }
        try {
            byte[] bytes = Files.readAllBytes(metadataPath);
            if (bytes.length < Long.BYTES) {
                LOG.warn("Sequence number metadata truncated — falling back to 0");
                return 0L;
            }
            return ByteBuffer.wrap(bytes).getLong();
        } catch (final IOException e) {
            LOG.warn("Failed to read sequence number metadata — falling back to 0", e);
            return 0L;
        }
    }

    /// Writes the last-assigned sequence number atomically using write-to-temp + atomic rename.
    ///
    /// @param sequenceNumber the last-assigned sequence number
    /// @throws UncheckedIOException if the write fails
    public void write(final long sequenceNumber) {
        try {
            Path temp = metadataPath.resolveSibling(metadataPath.getFileName() + ".tmp");
            ByteBuffer buf = ByteBuffer.allocate(Long.BYTES);
            buf.putLong(sequenceNumber);
            Files.write(temp, buf.array());
            Files.move(temp, metadataPath,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (final IOException e) {
            throw new UncheckedIOException("Failed to persist sequence number " + sequenceNumber, e);
        }
    }
}
