/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.HashSet;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// T-0539 (ADR 055, section 7) — a replica's checkpoints on disk: a directory of
/// [CheckpointFile]s, each named by a count that goes up.
///
/// A checkpoint is written to a temporary file, forced, renamed into place, and the directory
/// forced, so a crash leaves the last whole checkpoint. The two newest are kept, and one for each
/// hour of the history, for a restore of a shard's log. A newest checkpoint that is refused stops
/// the load: the store never falls back to an older one by itself.
///
/// Thread safety: none. The replica's applying thread writes; a copy for a peer reads a file
/// that, once named, never changes.
public final class CheckpointStore {

    private static final Logger LOG = LoggerFactory.getLogger(CheckpointStore.class);
    private static final String PREFIX = "checkpoint-";
    private static final String SUFFIX = ".ckpt";
    private static final String TEMPORARY = ".tmp";
    private static final int KEPT_NEWEST = 2;
    private static final long HOUR_MILLIS = Duration.ofHours(1).toMillis();

    private final Path directory;
    private final long historyMillis;

    /// Opens the store, and removes what a crash left of a write.
    ///
    /// @param directoryArg the replica's checkpoint directory; made if it is not there
    /// @param history how long one checkpoint an hour is kept
    /// @throws UncheckedIOException if the directory cannot be made or read
    public CheckpointStore(final Path directoryArg, final Duration history) {
        this.directory = directoryArg;
        this.historyMillis = history.toMillis();
        try {
            Files.createDirectories(directoryArg);
            try (DirectoryStream<Path> left = Files.newDirectoryStream(directoryArg, "*" + TEMPORARY)) {
                for (final Path file : left) {
                    Files.delete(file);
                    LOG.info("Removed {}, which an unfinished checkpoint write or copy left", file);
                }
            }
        } catch (final IOException e) {
            throw new UncheckedIOException("cannot open the checkpoint directory " + directoryArg, e);
        }
    }

    /// The store's directory.
    ///
    /// @return the directory
    public Path directory() {
        return directory;
    }

    /// The checkpoints in the store, by count.
    ///
    /// @return each checkpoint's file, oldest first
    public NavigableMap<Long, Path> checkpoints() {
        NavigableMap<Long, Path> found = new TreeMap<>();
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, PREFIX + "*" + SUFFIX)) {
            for (final Path file : files) {
                String name = String.valueOf(file.getFileName());
                String count = name.substring(PREFIX.length(), name.length() - SUFFIX.length());
                if (!count.isEmpty() && count.chars().allMatch(Character::isDigit)) {
                    found.put(Long.parseLong(count), file);
                }
            }
        } catch (final IOException e) {
            throw new UncheckedIOException("cannot read the checkpoint directory " + directory, e);
        }
        return found;
    }

    /// The newest checkpoint.
    ///
    /// @return its file, or `null` if the store is empty
    public @Nullable Path newest() {
        Map.Entry<Long, Path> last = checkpoints().lastEntry();
        return last == null ? null : last.getValue();
    }

    /// Loads the newest checkpoint.
    ///
    /// @param shardCount how many shards the replica is set to read
    /// @return the state, or `null` if the store is empty
    /// @throws AggregationException if the newest checkpoint is refused or does not fit: an older
    ///         one is never taken in its place
    public @Nullable OrderRecords load(final int shardCount) {
        Path file = newest();
        return file == null ? null : CheckpointFile.read(file, shardCount);
    }

    /// Writes a state as the store's newest checkpoint, and thins the older ones.
    ///
    /// @param records the state
    /// @return the checkpoint's file
    /// @throws UncheckedIOException if it cannot be written; the store then holds what it held
    public Path write(final OrderRecords records) {
        Path temporary = directory.resolve(PREFIX + "write" + TEMPORARY);
        CheckpointFile.write(records, temporary);
        return install(temporary);
    }

    /// The file that a copy of a peer's checkpoint is written to before it is installed.
    ///
    /// @return a temporary file in the store's directory
    public Path copyTarget() {
        return directory.resolve(PREFIX + "copy" + TEMPORARY);
    }

    /// Makes a whole, checked temporary file the store's newest checkpoint.
    ///
    /// @param temporary a file in the store's directory, forced to disk
    /// @return the checkpoint's file
    /// @throws AggregationException if the file is refused; it is then removed
    public Path install(final Path temporary) {
        try {
            try {
                CheckpointFile.check(temporary);
            } catch (final AggregationException e) {
                Files.deleteIfExists(temporary);
                throw e;
            }
            Map.Entry<Long, Path> last = checkpoints().lastEntry();
            long count = last == null ? 1 : last.getKey() + 1;
            Path file = directory.resolve(String.format("%s%020d%s", PREFIX, count, SUFFIX));
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE);
            force(directory);
            thin();
            return file;
        } catch (final IOException e) {
            throw new UncheckedIOException("cannot install a checkpoint in " + directory, e);
        }
    }

    /// Removes a checkpoint: a copy that its trial refused.
    ///
    /// @param file the checkpoint
    public void remove(final Path file) {
        try {
            Files.deleteIfExists(file);
            force(directory);
        } catch (final IOException e) {
            throw new UncheckedIOException("cannot remove checkpoint " + file, e);
        }
    }

    /// Keeps the two newest checkpoints, and of the others the newest of each hour within the
    /// history, by the files' times on disk, counted back from the newest one's. A file that
    /// cannot be removed is left and logged.
    private void thin() throws IOException {
        NavigableMap<Long, Path> all = checkpoints();
        if (all.isEmpty()) {
            return;
        }
        // "Now" is the time on disk of the checkpoint just written: the files' own clock, whatever
        // clock the venue runs on.
        long now = Files.getLastModifiedTime(all.lastEntry().getValue()).toMillis();
        Set<Long> hoursKept = new HashSet<>();
        int index = 0;
        for (final Map.Entry<Long, Path> entry : all.descendingMap().entrySet()) {
            index++;
            if (index <= KEPT_NEWEST) {
                continue;
            }
            long written = Files.getLastModifiedTime(entry.getValue()).toMillis();
            boolean keep = now - written <= historyMillis && hoursKept.add(written / HOUR_MILLIS);
            if (!keep) {
                try {
                    Files.delete(entry.getValue());
                } catch (final IOException e) {
                    LOG.warn("Cannot remove the old checkpoint {}", entry.getValue(), e);
                }
            }
        }
    }

    private static void force(final Path path) throws IOException {
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }
}
