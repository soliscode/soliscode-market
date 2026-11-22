/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// Registry of Artio engine temp-dir artifacts, deleted on context close
/// (T-0155).
///
/// Every `FixEngine` launch creates a UUID-named `logFileDir` (sequence
/// number files, recordings — tens of MB) and a 4 MB monitoring file
/// under `java.io.tmpdir`. `deleteLogFileDirOnStart(true)` never fires
/// because each launch uses a fresh UUID path, so before T-0155 these
/// artifacts accumulated forever — a measured ~9 GB per system-test
/// suite run, which filled the development machine's disk and produced
/// the chronic mmap-stall flakes (Aeron term buffers and Chronicle
/// queues silently lose messages under disk-space pressure).
///
/// Wiring: the registry is a bean created **before** the engine beans
/// (they take it as a constructor argument), so Spring destroys it
/// **after** the engines have closed — the files are unmapped before
/// deletion. Paths are always under `java.io.tmpdir` by construction
/// (see the three `launch*` call sites); these dirs are inherently
/// ephemeral — durable recovery state lives in Chronicle Queue, never
/// here.
///
/// T-0262: the registry also decides where the files go. Every Artio and Aeron working file of
/// the venue (engine log directories and monitoring files, library monitoring files, the Aeron
/// directory) is made by [#newPath] under one base directory: `market.work-dir` when set,
/// otherwise `java.io.tmpdir` as before. A base directory the venue created itself is removed
/// with the rest.
public final class ArtioTempArtifacts {

    private static final Logger LOG = LoggerFactory.getLogger(ArtioTempArtifacts.class);

    private final List<Path> paths = new CopyOnWriteArrayList<>();
    private final Path baseDir;
    private final boolean ownsBaseDir;

    /// Creates an empty registry whose paths go under `java.io.tmpdir`.
    public ArtioTempArtifacts() {
        this(Path.of(System.getProperty("java.io.tmpdir", "/tmp")), false);
    }

    private ArtioTempArtifacts(final Path baseDirArg, final boolean ownsBaseDirArg) {
        this.baseDir = baseDirArg.toAbsolutePath();
        this.ownsBaseDir = ownsBaseDirArg;
    }

    /// T-0262 — a registry whose paths go under `workDir`, created if it does not exist. A
    /// directory created here is removed by [#deleteAll] once it is empty of the venue's files.
    ///
    /// @param workDir the venue's working directory (`market.work-dir`), or blank for
    ///        `java.io.tmpdir`
    /// @return the registry
    /// @throws IllegalStateException if the directory cannot be created
    public static ArtioTempArtifacts in(final String workDir) {
        if (workDir == null || workDir.isBlank()) {
            return new ArtioTempArtifacts();
        }
        Path dir = Path.of(workDir.trim()).toAbsolutePath();
        boolean created = !Files.exists(dir);
        try {
            Files.createDirectories(dir);
        } catch (final IOException e) {
            throw new IllegalStateException("market.work-dir: cannot create " + dir + ": " + e.getMessage(), e);
        }
        LOG.info("Artio and Aeron working files go under {} (market.work-dir)", dir);
        return new ArtioTempArtifacts(dir, created);
    }

    /// The directory the venue's working files go under.
    ///
    /// @return the base directory
    public Path baseDir() {
        return baseDir;
    }

    /// T-0262 — a new, unique path under the base directory for a working file or directory,
    /// registered for deletion on context close. Nothing is created.
    ///
    /// @param prefix what the path is for, e.g. `artio-engine-md`
    /// @return the path
    public Path newPath(final String prefix) {
        return register(baseDir.resolve(prefix + "-" + UUID.randomUUID()));
    }

    /// T-0262 — a monitoring file for an Artio library, in a directory of its own under the base
    /// directory, registered for deletion. Artio's default (`fix-library-<id>` in the temporary
    /// folder) is never removed when the library closes.
    ///
    /// @param prefix what the file is for, e.g. `artio-library-oe`
    /// @return the file's path
    public String newMonitoringFile(final String prefix) {
        Path dir = newPath(prefix);
        try {
            Files.createDirectories(dir);
        } catch (final IOException e) {
            throw new IllegalStateException("cannot create " + dir + ": " + e.getMessage(), e);
        }
        return dir.resolve("monitoring").toString();
    }

    /// Registers a file or directory tree for deletion on context close.
    ///
    /// @param path the artifact path (file or directory)
    /// @return the same path, for fluent use at the construction site
    public Path register(final Path path) {
        paths.add(path);
        return path;
    }

    /// Registers an absolute path string for deletion on context close.
    ///
    /// @param absolutePath the artifact path
    /// @return the same string, for fluent use at the construction site
    public String register(final String absolutePath) {
        paths.add(Path.of(absolutePath));
        return absolutePath;
    }

    /// Deletes every registered artifact (recursively for directories).
    /// Best-effort: failures are logged and skipped — never thrown, this
    /// runs during context shutdown.
    public void deleteAll() {
        int deleted = 0;
        for (final Path p : paths) {
            try {
                if (Files.isDirectory(p)) {
                    try (Stream<Path> walk = Files.walk(p)) {
                        walk.sorted(Comparator.reverseOrder()).forEach(f -> {
                            try {
                                Files.deleteIfExists(f);
                            } catch (final IOException e) {
                                LOG.debug("Artio temp artifact not deleted: {} ({})", f, e.toString());
                            }
                        });
                    }
                } else {
                    Files.deleteIfExists(p);
                }
                deleted++;
            } catch (final IOException e) {
                LOG.warn("Artio temp artifact cleanup failed for {}: {}", p, e.toString());
            }
        }
        if (deleted > 0) {
            LOG.info("Artio temp artifacts deleted: {} of {} registered", deleted, paths.size());
        }
        paths.clear();
        if (ownsBaseDir) {
            try {
                Files.deleteIfExists(baseDir);
            } catch (final IOException e) {
                LOG.info("Working directory {} not removed: {}", baseDir, e.toString());
            }
        }
    }
}
