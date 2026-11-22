/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.CRC32;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// T-0210: venue snapshot files in one directory.
///
/// Each snapshot is `venue-<seqNo>.snap`: the [VenueSnapshots] bytes followed by a CRC32 trailer.
/// It is written to a temporary file and atomically renamed, so a crash never leaves a partial
/// file under the final name; [#latest] also skips any file whose CRC does not match. Only the
/// newest [#retain] snapshots are kept.
///
/// Thread safety: [#write] from the snapshot I/O thread, [#latest] during recovery; not concurrent.
public final class VenueSnapshotStore {

    private static final Logger LOG = LoggerFactory.getLogger(VenueSnapshotStore.class);
    private static final String PREFIX = "venue-";
    private static final String SUFFIX = ".snap";

    private final Path dir;
    private final int retain;

    /// Creates a store.
    ///
    /// @param dirArg the snapshot directory (created if missing)
    /// @param retainArg how many snapshots to keep (at least 1)
    public VenueSnapshotStore(final Path dirArg, final int retainArg) {
        this.dir = dirArg;
        this.retain = Math.max(1, retainArg);
    }

    /// Writes a snapshot and prunes older ones.
    ///
    /// @param seqNo the snapshot's sequence number
    /// @param bytes the snapshot
    public void write(final long seqNo, final byte[] bytes) {
        try {
            Files.createDirectories(dir);
            CRC32 crc = new CRC32();
            crc.update(bytes);
            ByteBuffer file = ByteBuffer.allocate(bytes.length + Integer.BYTES);
            file.put(bytes).putInt((int) crc.getValue());
            Path target = dir.resolve(fileName(seqNo));
            Path tmp = dir.resolve(fileName(seqNo) + ".tmp");
            Files.write(tmp, file.array());
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            prune();
        } catch (final IOException e) {
            throw new UncheckedIOException("Writing venue snapshot " + seqNo + " to " + dir + " failed", e);
        }
    }

    /// Returns the newest snapshot whose CRC is valid, or `null` if there is none.
    ///
    /// @return the snapshot bytes (without the trailer), or `null`
    public byte @Nullable [] latest() {
        for (final Path file : snapshotsNewestFirst()) {
            try {
                byte[] data = Files.readAllBytes(file);
                if (data.length <= Integer.BYTES) {
                    LOG.warn("Venue snapshot {} is truncated; skipped", file);
                    continue;
                }
                int bodyLength = data.length - Integer.BYTES;
                CRC32 crc = new CRC32();
                crc.update(data, 0, bodyLength);
                int stored = ByteBuffer.wrap(data, bodyLength, Integer.BYTES).getInt();
                if ((int) crc.getValue() != stored) {
                    LOG.warn("Venue snapshot {} fails its CRC; skipped", file);
                    continue;
                }
                byte[] body = new byte[bodyLength];
                System.arraycopy(data, 0, body, 0, bodyLength);
                return body;
            } catch (final IOException e) {
                LOG.warn("Venue snapshot {} unreadable ({}); skipped", file, e.toString());
            }
        }
        return null;
    }

    private void prune() throws IOException {
        List<Path> files = snapshotsNewestFirst();
        for (int i = retain; i < files.size(); i++) {
            Files.deleteIfExists(files.get(i));
        }
    }

    private List<Path> snapshotsNewestFirst() {
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> files = Files.list(dir)) {
            List<Path> snapshots = new ArrayList<>();
            files.filter(f -> {
                String name = f.getFileName().toString();
                return name.startsWith(PREFIX) && name.endsWith(SUFFIX);
            }).forEach(snapshots::add);
            snapshots.sort(Comparator.comparingLong(VenueSnapshotStore::seqNoOf).reversed());
            return snapshots;
        } catch (final IOException e) {
            throw new UncheckedIOException("Listing venue snapshots in " + dir + " failed", e);
        }
    }

    private static String fileName(final long seqNo) {
        return PREFIX + String.format("%020d", seqNo) + SUFFIX;
    }

    private static long seqNoOf(final Path file) {
        String name = file.getFileName().toString();
        try {
            return Long.parseLong(name.substring(PREFIX.length(), name.length() - SUFFIX.length()));
        } catch (final NumberFormatException e) {
            return -1L;
        }
    }
}
