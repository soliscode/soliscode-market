/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileVisitOption;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.stream.Stream;

import org.jspecify.annotations.Nullable;

/// T-0182 (Feature 040 §6.2): the order-entry session store says which format its session keys have.
/// Artio cannot read keys of another format, and opens such a store as an empty one, with no
/// error: the sessions' numbers and messages would seem to have gone.
///
/// The marker is a file named [#FILE_NAME] in `market.persistence.session-path`. [#require] is called
/// before anything in the store is created or opened:
/// - with data in `engine`, `archive` or `sequence-resets`, the marker must be this format's, or
///   start-up is refused and the store is not changed;
/// - with none, any marker is replaced, so what the refusal tells the operator to do always works.
///
/// Data is a regular file under `engine` or `archive`, through symbolic links too (a directory
/// may be on another disk), a link there whose target is not (its disk may not be mounted), or a
/// `sequence-resets` file. With no data, but an `engine` or `archive` that is not a directory (such a
/// link, for one), nothing is marked and start-up fails. `fixp`, beside them, is not the store's.
final class SessionStoreMarker {

    /// The marker's file name.
    static final String FILE_NAME = "session-format";
    /// The format of the session keys ([com.soliscode.market.session.fixoe.VersionedSessionIdStrategy]).
    static final int FORMAT = 2;

    private static final String TEMPORARY = FILE_NAME + ".tmp";
    private static final List<String> DIRECTORIES = List.of("engine", "archive");

    private SessionStoreMarker() {
    }

    /// Checks the store, and marks it when it holds no data.
    ///
    /// @param store `market.persistence.session-path`
    /// @throws IllegalStateException if its data is of another format, or of none (start-up fails)
    /// @throws IOException if the store cannot be read, or an empty one cannot be marked
    static void require(final Path store) throws IOException {
        if (!holdsData(store)) {
            requireDirectories(store);
            mark(store);
            return;
        }
        String problem = problem(store.resolve(FILE_NAME));
        if (problem != null) {
            throw new IllegalStateException("Start-up refused. The order-entry session store at " + store + " "
                    + problem + ". The session store was not opened or changed. Stop the venue and move engine,"
                    + " archive and sequence-resets out of " + store + " together. Do not delete them. Then start"
                    + " again.");
        }
    }

    /// What is wrong with the marker of a store with data, or `null`.
    private static @Nullable String problem(final Path marker) {
        if (!Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) {
            return "has data but no " + FILE_NAME + " marker";
        }
        String text;
        try {
            text = Files.readString(marker, StandardCharsets.UTF_8);
        } catch (final IOException e) {
            text = "";
        }
        if (text.equals(FORMAT + "\n")) {
            return null;
        }
        return text.matches("[0-9]{1,9}\n") && Integer.parseInt(text.trim()) != FORMAT
                ? "has format " + Integer.parseInt(text.trim()) + ", not " + FORMAT
                : "has a " + FILE_NAME + " marker that cannot be read";
    }

    private static boolean holdsData(final Path store) throws IOException {
        if (Files.exists(store.resolve(OrderEntrySessionStore.SEQUENCE_RESETS_FILE), LinkOption.NOFOLLOW_LINKS)) {
            return true;
        }
        for (final String name : DIRECTORIES) {
            Path directory = store.resolve(name);
            if (Files.isDirectory(directory)) {
                try (Stream<Path> files = Files.walk(directory, FileVisitOption.FOLLOW_LINKS)) {
                    if (files.anyMatch(file -> Files.isRegularFile(file) || !Files.exists(file))) {
                        return true;
                    }
                } catch (final UncheckedIOException e) {
                    throw e.getCause(); // a part that cannot be read, or a loop: never taken as empty
                }
            }
        }
        return false;
    }

    /// Checks that `engine` and `archive` can be made, before the store is marked. One that is there and
    /// is not a directory may be a link to a disk that is not mounted: once it was, its data would be
    /// taken for this format's. The error is the one that making the directory gives.
    private static void requireDirectories(final Path store) throws IOException {
        for (final String name : DIRECTORIES) {
            Path directory = store.resolve(name);
            if (Files.exists(directory, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(directory)) {
                throw new FileAlreadyExistsException(directory.toString());
            }
        }
    }

    /// Marks an empty store. Each step is on disk before the next, and the caller creates `engine` and
    /// `archive` only after the last, so a crash leaves either no data or a marked store.
    private static void mark(final Path store) throws IOException {
        Deque<Path> created = new ArrayDeque<>();
        for (Path p = store.toAbsolutePath(); p != null && !Files.exists(p); p = p.getParent()) {
            created.push(p);
        }
        Files.createDirectories(store);
        for (final Path directory : created) {
            Path parent = directory.getParent();
            if (parent != null) {
                force(parent);
            }
        }
        Path temporary = store.resolve(TEMPORARY);
        try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING)) {
            ByteBuffer text = ByteBuffer.wrap((FORMAT + "\n").getBytes(StandardCharsets.UTF_8));
            while (text.hasRemaining()) {
                channel.write(text);
            }
            channel.force(true);
        }
        Files.move(temporary, store.resolve(FILE_NAME), StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING);
        force(store);
    }

    private static void force(final Path directory) throws IOException {
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }
}
