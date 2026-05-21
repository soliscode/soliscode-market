package com.soliscode.market.session;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// CSV-backed implementation of `ReferencePriceStore`.
///
/// File format: one line per instrument:
/// `instrumentId,clobLastPx,rfqLastPx,lastUpdateSource,epochMillis`
///
/// Configured via `market.session.reference-price.file-path`.
public final class FileReferencePriceStore implements ReferencePriceStore {

    private static final Logger log = LoggerFactory.getLogger(FileReferencePriceStore.class);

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
            log.warn("Reference price file not found: {} -- starting with empty cache", filePath);
            return;
        }
        try (BufferedReader reader = Files.newBufferedReader(filePath)) {
            String line;
            while ((line = reader.readLine())
                    != null) {
                line = line.trim();
                if (line.isEmpty()
                        || line.startsWith("#")) {
                    continue;
                }
                String[] parts = line.split(",", -1);
                if (parts.length < 4) {
                    log.warn("Skipping malformed reference price line: {}", line);
                    continue;
                }
                int instrumentId = Integer.parseInt(parts[0].trim());
                long clobLastPx  = Long.parseLong(parts[1].trim());
                long rfqLastPx   = Long.parseLong(parts[2].trim());
                cache.seed(instrumentId, clobLastPx, rfqLastPx);
            }
            log.info("Loaded reference prices from {}", filePath);
        } catch (IOException e) {
            log.error("Failed to load reference prices from {}", filePath, e);
        }
    }

    @Override
    public void persist(final LastTradePriceCache cache) {
        // For each entry in the cache, write a CSV line.
        // Since LastTradePriceCache does not expose an iterator, persistence is handled
        // by the caller supplying the instrument list. This implementation provides the
        // write mechanism; market-app wires the iteration.
        log.warn("FileReferencePriceStore.persist() called — iteration must be supplied by market-app");
    }

    /// Writes a single instrument's reference price to the file (append mode during iteration).
    ///
    /// @param instrumentId the instrument identifier
    /// @param clobLastPx the last CLOB trade price (fixed-point x 10,000)
    /// @param rfqLastPx the last RFQ trade price (fixed-point x 10,000)
    /// @param lastUpdateSource the source that last updated the price
    /// @param epochMillis the timestamp of the last update in epoch milliseconds
    public void persistEntry(final int instrumentId, final long clobLastPx, final long rfqLastPx,
            final int lastUpdateSource, final long epochMillis) {
        try (BufferedWriter writer = Files.newBufferedWriter(filePath,
                StandardOpenOption.CREATE,
                StandardOpenOption.APPEND)) {
            writer.write(instrumentId + "," + clobLastPx + "," + rfqLastPx + ","
                    + lastUpdateSource + "," + epochMillis);
            writer.newLine();
        } catch (IOException e) {
            log.error("Failed to persist reference price for instrumentId={}", instrumentId, e);
        }
    }
}
