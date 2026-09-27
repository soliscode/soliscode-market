package com.soliscode.market.eventfeed.checkpoint;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// A [CheckpointStore] backed by one feed-owned text file of `source=index`
/// lines, replaced atomically (write to a sibling temp file, then rename).
///
/// The file must not live inside any venue queue directory (ADR-037 rule I-2):
/// the constructor rejects such a path. An unreadable or malformed file is
/// logged and treated as "no checkpoint", so the feed cold-starts and
/// re-emits (full rows are idempotent) instead of wedging.
///
/// Thread safety: used by the single feed thread only.
public final class FileCheckpointStore implements CheckpointStore {

    private static final Logger log = LoggerFactory.getLogger(FileCheckpointStore.class);

    private static final String HEADER = "# market-event-feed checkpoint v1";

    private final Path file;

    /// Creates a store at `fileArg`.
    ///
    /// @param fileArg the checkpoint file (feed-owned)
    /// @param venueDirs the venue queue directories the feed reads; the file
    ///        may not be inside any of them
    /// @throws IllegalArgumentException if `fileArg` is inside a venue directory
    public FileCheckpointStore(final Path fileArg, final Collection<Path> venueDirs) {
        Path normalised = fileArg.toAbsolutePath().normalize();
        for (Path venueDir : venueDirs) {
            if (normalised.startsWith(venueDir.toAbsolutePath().normalize())) {
                throw new IllegalArgumentException("checkpoint file " + fileArg
                        + " is inside venue directory " + venueDir + " (ADR-037 rule I-2)");
            }
        }
        this.file = normalised;
    }

    /// Returns the checkpoint file path.
    ///
    /// @return the checkpoint file path
    public Path file() {
        return file;
    }

    @Override
    public Map<String, Long> load() {
        if (!Files.exists(file)) {
            return Map.of();
        }
        try {
            Map<String, Long> positions = new LinkedHashMap<>();
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String trimmed = line.strip();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    continue;
                }
                int eq = trimmed.indexOf('=');
                if (eq <= 0) {
                    throw new IllegalStateException("malformed line: " + trimmed);
                }
                positions.put(trimmed.substring(0, eq), Long.parseLong(trimmed.substring(eq + 1)));
            }
            return positions;
        } catch (IOException | RuntimeException e) {
            log.warn("checkpoint {} unreadable, cold-starting: {}", file, e.toString());
            return Map.of();
        }
    }

    @Override
    public void save(final Map<String, Long> positions) {
        List<String> lines = new ArrayList<>();
        lines.add(HEADER);
        new TreeMap<>(positions).forEach((source, index) -> lines.add(source + "=" + index));
        Path temp = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            Path parent = file.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.write(temp, lines, StandardCharsets.UTF_8);
            try {
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("cannot write checkpoint " + file, e);
        }
    }
}
