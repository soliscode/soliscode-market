package com.soliscode.market.matching;

import java.io.IOException;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.TradingState;

/// Loads the latest valid snapshot per instrument from the snapshot directory.
///
/// Scans for `{instrumentId}_{seqNo}.snap` files, selects the snapshot with
/// the highest `seqNo` per instrument, validates CRC32, and returns a map
/// of instrumentId to loaded state.
///
/// If a snapshot's CRC32 is invalid, it is skipped and the next-oldest is
/// tried. If no valid snapshot exists, signals replay from the start of the
/// command log by returning an empty result for that instrument.
///
/// Thread safety: called during single-threaded recovery startup.
public final class SnapshotLoader {

    private static final Logger log =
            LoggerFactory.getLogger(SnapshotLoader.class);

    /// CRC32 trailer size in bytes.
    private static final int TRAILER_SIZE = 4;

    /// Header size: instrumentId(4) + logPosition(8)
    ///              + tradingState(4) + lastTradePx(8) = 24 bytes.
    private static final int HEADER_SIZE = 24;

    private final Path snapshotDir;

    /// Creates a snapshot loader for the given directory.
    ///
    /// @param snapshotDirArg the directory containing snapshot files
    public SnapshotLoader(final Path snapshotDirArg) {
        this.snapshotDir = snapshotDirArg;
    }

    /// Loaded snapshot state for a single instrument.
    ///
    /// @param instrumentId the instrument identifier
    /// @param snapshotSeqNo the sequencer log position at snapshot time
    /// @param tradingState the trading state at snapshot time
    /// @param lastTradePx the last trade price at snapshot time
    /// @param orders loaded order entries (bid and ask combined)
    /// @param stops loaded stop entries
    public record InstrumentSnapshot(
            int instrumentId,
            long snapshotSeqNo,
            TradingState tradingState,
            long lastTradePx,
            List<OrderEntryData> orders,
            List<StopEntryData> stops) {}

    /// Flat data record for a resting order from a snapshot.
    ///
    /// @param orderId the order ID
    /// @param price the price
    /// @param quantity the quantity
    /// @param entryNanos the entry timestamp
    /// @param accountId the account ID
    /// @param firmId the firm ID
    /// @param displayQty the display quantity
    /// @param minQty the minimum fill quantity
    public record OrderEntryData(
            long orderId, long price, long quantity, long entryNanos,
            int accountId, int firmId, long displayQty, long minQty) {}

    /// Flat data record for a stop entry from a snapshot.
    ///
    /// @param orderId the order ID
    /// @param stopPrice the trigger price
    /// @param orderType the order type wire value
    /// @param limitPrice the limit price
    /// @param side the side wire value
    /// @param quantity the quantity
    /// @param accountId the account ID
    /// @param firmId the firm ID
    /// @param sessionId the session ID
    /// @param state the stop state code
    /// @param entryNanos the entry timestamp
    /// @param displayQty the display quantity
    /// @param minQty the minimum fill quantity
    public record StopEntryData(
            long orderId, long stopPrice, int orderType, long limitPrice,
            int side, long quantity, int accountId, int firmId,
            int sessionId, int state, long entryNanos,
            long displayQty, long minQty) {}

    /// Scans the snapshot directory and loads the latest valid snapshot
    /// per instrument.
    ///
    /// @return a map of instrumentId to loaded snapshot state; empty map
    ///         if no valid snapshots found
    public Map<Integer, InstrumentSnapshot> loadAll() {
        if (!Files.isDirectory(snapshotDir)) {
            log.info("Snapshot directory does not exist: {}"
                    + " -- replay from start of command log",
                    snapshotDir);
            return new HashMap<>();
        }

        // Collect all snapshot files grouped by instrumentId,
        // sorted by seqNo descending
        Map<Integer, List<SnapshotFileEntry>> byInstrument =
                new HashMap<>();
        try (DirectoryStream<Path> stream =
                Files.newDirectoryStream(snapshotDir, "*.snap")) {
            for (Path path : stream) {
                SnapshotFileEntry entry = parseFileName(path);
                if (entry != null) {
                    byInstrument
                            .computeIfAbsent(entry.instrumentId,
                                    k -> new ArrayList<>())
                            .add(entry);
                }
            }
        } catch (IOException e) {
            log.warn("Failed to scan snapshot directory {}: {}",
                    snapshotDir, e.getMessage());
            return new HashMap<>();
        }

        Map<Integer, InstrumentSnapshot> result = new HashMap<>();

        for (var entry : byInstrument.entrySet()) {
            List<SnapshotFileEntry> files = entry.getValue();
            // Sort by seqNo descending (try newest first)
            files.sort((a, b) -> Long.compare(b.seqNo, a.seqNo));

            for (SnapshotFileEntry file : files) {
                InstrumentSnapshot snapshot = tryLoad(file.path);
                if (snapshot != null) {
                    result.put(entry.getKey(), snapshot);
                    log.info("Loaded snapshot for instrument {}"
                            + " at seqNo {}",
                            entry.getKey(), snapshot.snapshotSeqNo);
                    break;
                }
            }
        }

        log.info("Loaded {} instrument snapshots", result.size());
        return result;
    }

    // -----------------------------------------------------------------------
    // Internal helpers
    // -----------------------------------------------------------------------

    private record SnapshotFileEntry(
            int instrumentId, long seqNo, Path path) {}

    private static @Nullable SnapshotFileEntry parseFileName(final Path path) {
        String name = path.getFileName().toString();
        // Expected: {instrumentId}_{seqNo}.snap
        if (!name.endsWith(".snap")) {
            return null;
        }
        String base = name.substring(0, name.length() - 5);
        int underscore = base.indexOf('_');
        if (underscore <= 0 || underscore >= base.length() - 1) {
            return null;
        }
        try {
            int instrumentId = Integer.parseInt(
                    base.substring(0, underscore));
            long seqNo = Long.parseLong(
                    base.substring(underscore + 1));
            return new SnapshotFileEntry(instrumentId, seqNo, path);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private @Nullable InstrumentSnapshot tryLoad(final Path path) {
        try {
            byte[] data = Files.readAllBytes(path);
            if (data.length < HEADER_SIZE + TRAILER_SIZE) {
                log.warn("Snapshot file too small: {}", path);
                return null;
            }

            // Validate CRC32
            int bodyLength = data.length - TRAILER_SIZE;
            CRC32 crc = new CRC32();
            crc.update(data, 0, bodyLength);
            int expectedCrc = (int) crc.getValue();

            ByteBuffer trailer = ByteBuffer.wrap(
                    data, bodyLength, TRAILER_SIZE);
            int storedCrc = trailer.getInt();

            if (expectedCrc != storedCrc) {
                log.warn("CRC32 mismatch for snapshot {}: expected={}"
                        + " stored={}", path, expectedCrc, storedCrc);
                return null;
            }

            // Parse body
            ByteBuffer buf = ByteBuffer.wrap(data, 0, bodyLength);

            int instrumentId = buf.getInt();
            long logPosition = buf.getLong();
            int tradingStateOrd = buf.getInt();
            long lastTradePx = buf.getLong();

            TradingState resolved = TradingState.fromWireValue(tradingStateOrd);
            TradingState tradingState = resolved != null ? resolved : TradingState.CONTINUOUS;

            // Read bid orders
            List<OrderEntryData> orders = new ArrayList<>();
            if (buf.remaining() >= 4) {
                int bidCount = buf.getInt();
                for (int i = 0; i < bidCount; i++) {
                    orders.add(readOrderEntry(buf));
                }
            }

            // Read ask orders
            if (buf.remaining() >= 4) {
                int askCount = buf.getInt();
                for (int i = 0; i < askCount; i++) {
                    orders.add(readOrderEntry(buf));
                }
            }

            // Read stop entries
            List<StopEntryData> stops = new ArrayList<>();
            if (buf.remaining() >= 4) {
                int stopCount = buf.getInt();
                for (int i = 0; i < stopCount; i++) {
                    stops.add(readStopEntry(buf));
                }
            }

            // Peg section (Feature 025): read count; peg state recovered via command log replay
            if (buf.remaining() >= 4) {
                buf.getInt(); // pegCount placeholder — entries not persisted in this version
            }

            return new InstrumentSnapshot(instrumentId, logPosition,
                    tradingState, lastTradePx, orders, stops);

        } catch (IOException | BufferUnderflowException e) {
            log.warn("Failed to load snapshot {}: {}",
                    path, e.getMessage());
            return null;
        }
    }

    private static OrderEntryData readOrderEntry(final ByteBuffer buf) {
        return new OrderEntryData(
                buf.getLong(),   // orderId
                buf.getLong(),   // price
                buf.getLong(),   // quantity
                buf.getLong(),   // entryNanos
                buf.getInt(),    // accountId
                buf.getInt(),    // firmId
                buf.getLong(),   // displayQty
                buf.getLong());  // minQty
    }

    private static StopEntryData readStopEntry(final ByteBuffer buf) {
        return new StopEntryData(
                buf.getLong(),   // orderId
                buf.getLong(),   // stopPrice
                buf.getInt(),    // orderType
                buf.getLong(),   // limitPrice
                buf.getInt(),    // side
                buf.getLong(),   // quantity
                buf.getInt(),    // accountId
                buf.getInt(),    // firmId
                buf.getInt(),    // sessionId
                buf.getInt(),    // state
                buf.getLong(),   // entryNanos
                buf.getLong(),   // displayQty
                buf.getLong());  // minQty
    }
}
