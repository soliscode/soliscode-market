/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

import com.soliscode.market.api.PriceScale;

/// T-0290 (ADR 046 §5): a store that holds prices records the price scale it was written at, so a
/// process never misreads one written at another scale.
///
/// The marker is a file named [#FILE_NAME] at the store's root, holding the decimals of the scale
/// (`9`). [#require] is called before a store is opened:
/// - a store with no data yet (no directory, or no data files in it) gets the marker and opens;
/// - a store with the marker for this scale opens;
/// - a store with data and no marker was written at the old scale of 10⁴, and one with another
///   marker at that scale: either is refused, with a message telling the operator to start it
///   empty.
///
/// Data files are Chronicle Queue cycle files (`.cq4`) and Aeron Archive segments (`.rec`),
/// anywhere under the root. A directory holding only queue metadata (`.cq4t`, created by a reader
/// that opened it first) holds no data.
public final class PriceScaleMarker {

    /// The marker's file name.
    public static final String FILE_NAME = "price-scale";

    private PriceScaleMarker() {
    }

    /// Checks the store at `root` against the venue's price scale, marking it when it holds no
    /// data yet.
    ///
    /// @param root  the store's root directory
    /// @param store what the store is, for the message (e.g. "event log")
    /// @throws IllegalStateException if the store was written at another price scale
    public static void require(final Path root, final String store) {
        String expected = Integer.toString(PriceScale.DECIMALS);
        Path marker = root.resolve(FILE_NAME);
        try {
            if (Files.isRegularFile(marker)) {
                String found = Files.readString(marker, StandardCharsets.UTF_8).trim();
                if (!found.equals(expected)) {
                    throw refused(root, store, "is marked as written at " + found + " price decimals");
                }
                return;
            }
            if (holdsData(root)) {
                throw refused(root, store, "holds data written before T-0290, at 4 price decimals");
            }
            Files.createDirectories(root);
            Files.writeString(marker, expected + "\n", StandardCharsets.UTF_8);
        } catch (final IOException e) {
            throw new UncheckedIOException("cannot check the price scale of the " + store + " at " + root, e);
        }
    }

    /// Whether any data file lies under `root`.
    ///
    /// @param root the store's root directory
    /// @return `true` if it holds data
    /// @throws IOException if the directory cannot be read
    static boolean holdsData(final Path root) throws IOException {
        if (!Files.isDirectory(root)) {
            return false;
        }
        try (Stream<Path> files = Files.walk(root)) {
            return files.anyMatch(p -> {
                String name = p.getFileName().toString();
                return Files.isRegularFile(p) && (name.endsWith(".cq4") || name.endsWith(".rec"));
            });
        }
    }

    private static IllegalStateException refused(final Path root, final String store, final String why) {
        return new IllegalStateException("The " + store + " at " + root + " " + why + "; the venue now holds"
                + " prices to " + PriceScale.DECIMALS + " decimals (ADR 046) and would misread it. Start the "
                + store + " empty: move or delete " + root + " (T-0290).");
    }
}
