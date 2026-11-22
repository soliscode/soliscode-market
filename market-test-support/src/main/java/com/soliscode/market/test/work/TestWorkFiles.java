/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.work;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/// T-0262 — working files the test clients make (an Artio library's monitoring file), removed
/// when the client stops, or, for a client a shared test context never stops, when the JVM
/// exits. Artio puts a library's monitoring file in `fix-library-<id>` under the temporary
/// folder by default and never removes it: 4 MB for every client ever started.
public final class TestWorkFiles {

    private static final Set<Path> DIRS = ConcurrentHashMap.newKeySet();

    static {
        Runtime.getRuntime().addShutdownHook(new Thread(TestWorkFiles::deleteAll, "test-work-files-cleanup"));
    }

    private TestWorkFiles() {
    }

    /// A monitoring file for an Artio library, in a new directory under `java.io.tmpdir`.
    ///
    /// @param prefix what it is for
    /// @return the file's path
    public static Path newMonitoringFile(final String prefix) {
        Path dir = Path.of(System.getProperty("java.io.tmpdir", "/tmp"), prefix + "-" + UUID.randomUUID());
        try {
            Files.createDirectories(dir);
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
        DIRS.add(dir);
        return dir.resolve("monitoring");
    }

    /// Removes the directory of a file made by [#newMonitoringFile].
    ///
    /// @param file the file
    public static void delete(final Path file) {
        Path dir = file.getParent();
        if (dir != null && DIRS.remove(dir)) {
            deleteTree(dir);
        }
    }

    private static void deleteAll() {
        for (final Path dir : DIRS) {
            deleteTree(dir);
        }
        DIRS.clear();
    }

    private static void deleteTree(final Path dir) {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (final IOException e) {
                    // best effort
                }
            });
        } catch (final IOException e) {
            // best effort
        }
    }
}
