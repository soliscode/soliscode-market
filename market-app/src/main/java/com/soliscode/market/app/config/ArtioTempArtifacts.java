package com.soliscode.market.app.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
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
public final class ArtioTempArtifacts {

    private static final Logger LOG = LoggerFactory.getLogger(ArtioTempArtifacts.class);

    private final List<Path> paths = new CopyOnWriteArrayList<>();

    /// Creates an empty registry.
    public ArtioTempArtifacts() {
        // intentionally empty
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
                            } catch (IOException e) {
                                LOG.debug("Artio temp artifact not deleted: {} ({})", f, e.toString());
                            }
                        });
                    }
                } else {
                    Files.deleteIfExists(p);
                }
                deleted++;
            } catch (IOException e) {
                LOG.warn("Artio temp artifact cleanup failed for {}: {}", p, e.toString());
            }
        }
        if (deleted > 0) {
            LOG.info("Artio temp artifacts deleted: {} of {} registered", deleted, paths.size());
        }
        paths.clear();
    }
}
