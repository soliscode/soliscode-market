/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.audit;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// T-0524 (ADR 063, section 3): the file audit store's one state file for a matching cluster's output,
/// `{dir}/output-places`: the place reached in each shard of each log and, while a batch is being written, the
/// **pending** list of the files the batch appends to, with their lengths before it. It is always replaced whole
/// and atomically (a temporary file, forced, renamed, the directory forced), so the places and the pending list
/// change together:
///
///   - before a batch: `{the old places, pending}` ([#begin]);
///   - after it, once its lines are forced: `{the new places}` ([#commit]);
///   - a start, or a retry after a failed write, that finds a pending list cuts each file back to its length,
///     forces it, and writes `{the same places}` without the list ([#recover]).
///
/// So a crash between the lines and the places loses none and writes none twice.
///
/// Lines: `place <shard> <first incarnation hex> <incarnation hex> <command> <count> <record> <log position>` and
/// `pending <length> <file name>`.
///
/// Thread safety: the recorder's thread only.
final class OutputPlacesFile {

    /// The state file's name.
    static final String NAME = "output-places";

    private static final Logger LOG = LoggerFactory.getLogger(OutputPlacesFile.class);

    private final Path dir;
    private final Map<String, OutputPlace> places = new LinkedHashMap<>();
    private final Map<String, Long> pending = new LinkedHashMap<>();
    private boolean loaded;

    /// Creates the state over a directory; nothing is read until it is used.
    ///
    /// @param dirArg the audit directory
    OutputPlacesFile(final Path dirArg) {
        this.dir = dirArg;
    }

    /// The place kept for a shard in a log.
    ///
    /// @param shard the shard
    /// @param firstIncarnation the log's first incarnation
    /// @return the place, or `null`
    /// @throws IOException if the state cannot be read or recovered
    @Nullable OutputPlace place(final int shard, final long firstIncarnation) throws IOException {
        recover();
        return places.get(key(shard, firstIncarnation));
    }

    /// Cuts back what a batch that did not finish appended, if a pending list is kept, and forgets the list. Reads
    /// the state on first use.
    ///
    /// @throws IOException if a file cannot be cut back, or the state written
    void recover() throws IOException {
        load();
        if (pending.isEmpty()) {
            return;
        }
        for (final Map.Entry<String, Long> file : pending.entrySet()) {
            Path path = dir.resolve(file.getKey());
            if (Files.exists(path)) {
                try (FileChannel channel = FileChannel.open(path, StandardOpenOption.WRITE)) {
                    if (channel.size() > file.getValue()) {
                        channel.truncate(file.getValue());
                    }
                    channel.force(true);
                }
            }
        }
        pending.clear();
        save();
    }

    /// Before a batch: keeps the files it appends to with their lengths now, beside the places.
    ///
    /// @param files the files' names, in the directory
    /// @throws IOException if the state cannot be written
    void begin(final List<String> files) throws IOException {
        recover();
        for (final String file : files) {
            Path path = dir.resolve(file);
            pending.put(file, Files.exists(path) ? Files.size(path) : 0L);
        }
        save(true); // the pending list must be on disk before a line is appended (Codex's review of T-0524)
    }

    /// After a batch whose lines are forced: the new places, and no pending list.
    ///
    /// @param reached the place reached in each shard read
    /// @throws IOException if the state cannot be written
    void commit(final List<OutputPlace> reached) throws IOException {
        for (final OutputPlace place : reached) {
            places.put(key(place.shard(), place.firstIncarnation()), place);
        }
        pending.clear();
        save();
    }

    /// Forgets what is held, so that the next use reads the state file again: after a failed write, memory may
    /// say what the disk does not (a save that failed after the places changed in memory).
    void forget() {
        places.clear();
        pending.clear();
        loaded = false;
    }

    private static String key(final int shard, final long firstIncarnation) {
        return shard + ":" + Long.toHexString(firstIncarnation);
    }

    private void load() throws IOException {
        if (loaded) {
            return;
        }
        Path file = dir.resolve(NAME);
        if (Files.exists(file)) {
            for (final String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                read(line.strip(), file);
            }
        }
        loaded = true;
    }

    private void read(final String line, final Path file) throws IOException {
        if (line.isEmpty()) {
            return;
        }
        String[] f = line.split(" ", 3);
        try {
            if ("place".equals(f[0])) {
                String[] p = line.split(" ", 8);
                OutputPlace place = new OutputPlace(Long.parseUnsignedLong(p[2], 16), Long.parseUnsignedLong(p[3], 16),
                        Integer.parseInt(p[1]), Long.parseLong(p[4]), Integer.parseInt(p[5]), Long.parseLong(p[6]),
                        Long.parseLong(p[7]));
                places.put(key(place.shard(), place.firstIncarnation()), place);
            } else if ("pending".equals(f[0])) {
                pending.put(f[2], Long.parseLong(f[1]));
            } else {
                throw new IOException("unknown line '" + line + "' in " + file);
            }
        } catch (final RuntimeException e) {
            throw new IOException("unreadable line '" + line + "' in " + file, e);
        }
    }

    private void save() throws IOException {
        save(false);
    }

    /// Writes the state, replaced whole.
    ///
    /// @param mustForce whether a failure to force the directory after the rename fails the save: so for the pending
    ///        list before a batch; after a batch the new state is in place, and a failure is logged (a retry would
    ///        write the batch again)
    private void save(final boolean mustForce) throws IOException {
        Files.createDirectories(dir);
        List<String> lines = new ArrayList<>();
        for (final OutputPlace p : places.values()) {
            lines.add("place " + p.shard() + " " + Long.toHexString(p.firstIncarnation()) + " "
                    + Long.toHexString(p.incarnation()) + " " + p.commandNumber() + " " + p.count() + " "
                    + p.recordNumber() + " " + p.logPosition());
        }
        for (final Map.Entry<String, Long> file : pending.entrySet()) {
            lines.add("pending " + file.getValue() + " " + file.getKey());
        }
        Path temp = Files.createTempFile(dir, NAME + "_", ".tmp");
        try {
            Files.write(temp, lines, StandardCharsets.UTF_8);
            force(temp);
            Files.move(temp, dir.resolve(NAME), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
        try {
            force(dir);
        } catch (final IOException e) {
            if (mustForce) {
                throw e;
            }
            // The new state is in place: a failure here is not the write's (its retry would write the batch again),
            // only a power loss could still undo the rename.
            LOG.warn("Audit: the directory {} could not be forced to disk after its output places were saved: {}",
                    dir, e.toString());
        }
    }

    /// Forces a file, or a directory's entries, to disk.
    ///
    /// @param path the file or directory
    /// @throws IOException if it cannot be forced
    static void force(final Path path) throws IOException {
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }
}
