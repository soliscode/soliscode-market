/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.PriceScale;

/// CSV-backed implementation of `ReferencePriceStore`.
///
/// File format: one line per instrument:
/// `instrumentId,clobLastPx,rfqLastPx,lastUpdateSource,epochMillis`
///
/// T-0290 (ADR 046): the file starts with [#HEADER], `# price-scale 9`, and its prices are at the
/// venue's scale of 10⁹. A file without the header was written at the old scale of 10⁴; it is read
/// with each price × 10⁵ and rewritten with the header, so the previous close survives the change.
///
/// Configured via `market.session.reference-price.file-path`.
public final class FileReferencePriceStore implements ReferencePriceStore {


    /// The first line of a file whose prices are at the scale of 10⁹.
    static final String HEADER = "# price-scale " + PriceScale.DECIMALS;
    /// From the old scale (10⁴) to the new (10⁹).
    private static final long OLD_TO_NEW = PriceScale.UNIT / 10_000L;
    private static final Logger LOG = LoggerFactory.getLogger(FileReferencePriceStore.class);

    private final Path filePath;

    /// Creates a store backed by the given CSV file path.
    ///
    /// @param filePathArg the path to the reference price CSV file
    public FileReferencePriceStore(final String filePathArg) {
        this.filePath = Paths.get(filePathArg);
    }

    @Override
    public void loadInto(final LastTradePriceCache cache) {
        if (!Files.exists(filePath)) {
            LOG.warn("Reference price file not found: {} -- starting with empty cache", filePath);
            return;
        }
        try {
            List<String> lines = Files.readAllLines(filePath);
            boolean current = !lines.isEmpty() && HEADER.equals(lines.get(0).trim());
            List<String> migrated = new ArrayList<>();
            migrated.add(HEADER);
            for (final String raw : lines) {
                String line = raw.trim();
                if (line.isEmpty() || line.startsWith("#")) {
                    continue;
                }
                String[] parts = line.split(",", -1);
                if (parts.length < 4) {
                    LOG.warn("Skipping malformed reference price line: {}", line);
                    continue;
                }
                int instrumentId = Integer.parseInt(parts[0].trim());
                long clobLastPx  = Long.parseLong(parts[1].trim());
                long rfqLastPx   = Long.parseLong(parts[2].trim());
                if (!current) {
                    try {
                        clobLastPx = Math.multiplyExact(clobLastPx, OLD_TO_NEW);
                        rfqLastPx = Math.multiplyExact(rfqLastPx, OLD_TO_NEW);
                    } catch (final ArithmeticException e) {
                        LOG.warn("Skipping reference price too large for the new scale: {}", line);
                        continue;
                    }
                    parts[1] = Long.toString(clobLastPx);
                    parts[2] = Long.toString(rfqLastPx);
                    migrated.add(String.join(",", parts));
                }
                cache.seed(instrumentId, clobLastPx, rfqLastPx);
            }
            if (!current) {
                Path temp = filePath.resolveSibling(filePath.getFileName() + ".tmp");
                Files.write(temp, migrated);
                Files.move(temp, filePath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                LOG.info("Reference prices in {} converted to the price scale of 10^{} (T-0290)", filePath,
                        PriceScale.DECIMALS);
            }
            LOG.info("Loaded reference prices from {}", filePath);
        } catch (final IOException e) {
            LOG.error("Failed to load reference prices from {}", filePath, e);
        }
    }

    @Override
    public void persist(final LastTradePriceCache cache) {
        // For each entry in the cache, write a CSV line.
        // Since LastTradePriceCache does not expose an iterator, persistence is handled
        // by the caller supplying the instrument list. This implementation provides the
        // write mechanism; market-app wires the iteration.
        LOG.warn("FileReferencePriceStore.persist() called — iteration must be supplied by market-app");
    }

    /// Writes a single instrument's reference price to the file (append mode during iteration).
    ///
    /// @param instrumentId the instrument identifier
    /// @param clobLastPx the last CLOB trade price ([PriceScale])
    /// @param rfqLastPx the last RFQ trade price ([PriceScale])
    /// @param lastUpdateSource the source that last updated the price
    /// @param epochMillis the timestamp of the last update in epoch milliseconds
    public void persistEntry(final int instrumentId, final long clobLastPx, final long rfqLastPx,
            final int lastUpdateSource, final long epochMillis) {
        boolean created = !Files.exists(filePath);
        try (BufferedWriter writer = Files.newBufferedWriter(filePath,
                StandardOpenOption.CREATE,
                StandardOpenOption.APPEND)) {
            if (created) {
                writer.write(HEADER);
                writer.newLine();
            }
            writer.write(instrumentId + "," + clobLastPx + "," + rfqLastPx + ","
                    + lastUpdateSource + "," + epochMillis);
            writer.newLine();
        } catch (final IOException e) {
            LOG.error("Failed to persist reference price for instrumentId={}", instrumentId, e);
        }
    }
}
