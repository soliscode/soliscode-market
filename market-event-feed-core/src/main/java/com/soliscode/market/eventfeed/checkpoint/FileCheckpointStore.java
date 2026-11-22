/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.checkpoint;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.PriceScale;

/// A [CheckpointStore] backed by one feed-owned text file of `source=index` lines, plus one
/// `@state.<key>=<base64>` line per stateful projection (T-0197), replaced atomically (write to a
/// sibling temp file, then rename).
///
/// The file must not live inside any venue queue directory (ADR-037 rule I-2):
/// the constructor rejects such a path. An unreadable or malformed file is
/// logged and treated as "no checkpoint", so the feed cold-starts and
/// re-emits (full rows are idempotent) instead of wedging.
///
/// Thread safety: used by the single feed thread only.
public final class FileCheckpointStore implements CheckpointStore {

    private static final Logger LOG = LoggerFactory.getLogger(FileCheckpointStore.class);

    private static final String HEADER = "# market-event-feed checkpoint v2";
    private static final String STATE_PREFIX = "@state.";
    /// T-0290 (ADR 046): the line recording the price scale the projections' state was written at.
    private static final String PRICE_SCALE = "@price-scale";

    private final Path file;

    /// Creates a store at `fileArg`.
    ///
    /// @param fileArg the checkpoint file (feed-owned)
    /// @param venueDirs the venue queue directories the feed reads; the file
    ///        may not be inside any of them
    /// @throws IllegalArgumentException if `fileArg` is inside a venue directory
    public FileCheckpointStore(final Path fileArg, final Collection<Path> venueDirs) {
        Path normalised = fileArg.toAbsolutePath().normalize();
        for (final Path venueDir : venueDirs) {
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
    public Checkpoint load() {
        if (!Files.exists(file)) {
            return Checkpoint.EMPTY;
        }
        try {
            Map<String, Long> positions = new LinkedHashMap<>();
            Map<String, byte[]> states = new LinkedHashMap<>();
            String scale = null;
            for (final String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String trimmed = line.strip();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    continue;
                }
                int eq = trimmed.indexOf('=');
                if (eq <= 0) {
                    throw new IllegalStateException("malformed line: " + trimmed);
                }
                String name = trimmed.substring(0, eq);
                String value = trimmed.substring(eq + 1);
                if (name.equals(PRICE_SCALE)) {
                    scale = value;
                } else if (name.startsWith(STATE_PREFIX)) {
                    states.put(name.substring(STATE_PREFIX.length()), Base64.getDecoder().decode(value));
                } else {
                    positions.put(name, Long.parseLong(value));
                }
            }
            if (!Integer.toString(PriceScale.DECIMALS).equals(scale)) {
                LOG.warn("checkpoint {} was written before T-0290, with prices at 4 decimals; the venue now holds"
                        + " them to {} (ADR 046). Cold-starting from the start of the sources.", file,
                        PriceScale.DECIMALS);
                return Checkpoint.EMPTY;
            }
            return new Checkpoint(positions, states);
        } catch (final IOException | RuntimeException e) {
            LOG.warn("checkpoint {} unreadable, cold-starting: {}", file, e.toString());
            return Checkpoint.EMPTY;
        }
    }

    @Override
    public void save(final Checkpoint checkpoint) {
        List<String> lines = new ArrayList<>();
        lines.add(HEADER);
        lines.add(PRICE_SCALE + "=" + PriceScale.DECIMALS);
        new TreeMap<>(checkpoint.positions()).forEach((source, index) -> lines.add(source + "=" + index));
        new TreeMap<>(checkpoint.states()).forEach((key, state) ->
                lines.add(STATE_PREFIX + key + "=" + Base64.getEncoder().encodeToString(state)));
        Path temp = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            Path parent = file.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.write(temp, lines, StandardCharsets.UTF_8);
            try {
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (final AtomicMoveNotSupportedException e) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (final IOException e) {
            throw new UncheckedIOException("cannot write checkpoint " + file, e);
        }
    }
}
