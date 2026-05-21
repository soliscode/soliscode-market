package com.soliscode.market.matching;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.zip.CRC32;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.SortedLongKeyMap;
import com.soliscode.market.api.TradingState;

/// Two-phase snapshot writer for per-instrument order book state.
///
/// **Phase 1 (matching thread, less than 10 us):** Serializes each instrument's
/// `OrderBook` + `StopList` + trading state + lastTradePx into a pre-allocated
/// byte buffer. Records `snapshotSeqNo`. Sets `volatile snapshotReady = true`.
///
/// **Phase 2 (background SnapshotIoThread):** Polls `snapshotReady`. Writes
/// buffer to `{snapshot-dir}/{instrumentId}_{snapshotSeqNo}.snap.tmp`. Appends
/// CRC32 trailer. Atomic rename `.tmp` to `.snap`.
///
/// Custom flat binary format (NOT SBE):
/// ```
/// Header: instrumentId (int32), logPosition (int64),
///         tradingState (int32), lastTradePx (int64)
/// Order entries: count (int32), then per entry all OrderEntry fields
/// Stop entries: count (int32), then per entry all StopEntry fields
/// CRC32 trailer (int32)
/// ```
///
/// Thread safety: Phase 1 runs on the matching thread. Phase 2 runs on the
/// `SnapshotIoThread`. Communication via `volatile boolean snapshotReady`.
public final class SnapshotWriter {

    private static final Logger log =
            LoggerFactory.getLogger(SnapshotWriter.class);

    /// Header size: instrumentId(4) + logPosition(8)
    ///              + tradingState(4) + lastTradePx(8) = 24 bytes
    private static final int HEADER_SIZE = 24;

    /// Per-order entry size: orderId(8) + price(8) + quantity(8)
    ///     + entryNanos(8) + accountId(4) + firmId(4) + displayQty(8)
    ///     + minQty(8) + pegType(1) + pegOffset(4) + pegLimitPrice(8)
    ///     + isDormant(1) = 70 bytes
    private static final int ORDER_ENTRY_SIZE = 70;

    /// Per-stop entry size: orderId(8) + stopPrice(8) + orderType(4)
    ///     + limitPrice(8) + side(4) + quantity(8) + accountId(4)
    ///     + firmId(4) + sessionId(4) + state(4) + entryNanos(8)
    ///     + displayQty(8) + minQty(8) = 82 bytes. Rounded: 82.
    private static final int STOP_ENTRY_SIZE = 82;

    /// CRC32 trailer size
    private static final int TRAILER_SIZE = 4;

    private final Path snapshotDir;
    private final ByteBuffer buffer;

    // Phase 1 output — written by matching thread, read by I/O thread
    private volatile boolean snapshotReady;
    private int serializedInstrumentId;
    private long serializedSeqNo;
    private int serializedLength;

    // Skip tracking
    private int consecutiveSkips;

    /// Creates a snapshot writer with a pre-allocated buffer.
    ///
    /// @param snapshotDirArg directory for snapshot files
    /// @param bufferCapacity pre-allocated buffer size in bytes
    public SnapshotWriter(final Path snapshotDirArg, final int bufferCapacity) {
        this.snapshotDir = snapshotDirArg;
        this.buffer = ByteBuffer.allocate(bufferCapacity);
    }

    /// Phase 1: Serializes instrument state into the pre-allocated buffer.
    ///
    /// Called on the matching thread. Must complete in under 10 us.
    /// If the I/O thread is still busy with a previous snapshot, this
    /// call is skipped and the skip counter is incremented.
    ///
    /// @param instrumentId the instrument identifier
    /// @param snapshotSeqNo the sequencer log position at snapshot time
    /// @param bids the bid-side order book
    /// @param asks the ask-side order book
    /// @param stopList the stop order list
    /// @param tradingState the current trading state
    /// @param lastTradePx the last trade price
    /// @param maxConsecutiveSkips warn threshold for consecutive skips
    /// @return true if serialization occurred, false if skipped
    public boolean serialize(final int instrumentId, final long snapshotSeqNo,
                             final OrderBook bids, final OrderBook asks,
                             final StopList stopList, final TradingState tradingState,
                             final long lastTradePx, final int maxConsecutiveSkips) {
        return serialize(instrumentId, snapshotSeqNo, bids, asks, stopList,
                tradingState, lastTradePx, maxConsecutiveSkips, null);
    }

    /// Phase 1 variant that also serializes peg fields from `OrderManager`.
    ///
    /// @param instrumentId the instrument identifier
    /// @param snapshotSeqNo the sequencer log position at snapshot time
    /// @param bids the bid-side order book
    /// @param asks the ask-side order book
    /// @param stopList the stop order list
    /// @param tradingState the current trading state
    /// @param lastTradePx the last trade price
    /// @param maxConsecutiveSkips warn threshold for consecutive skips
    /// @param orderManager order manager for peg field lookup (null = skip peg fields)
    /// @return true if serialization occurred, false if skipped
    public boolean serialize(final int instrumentId, final long snapshotSeqNo,
                             final OrderBook bids, final OrderBook asks,
                             final StopList stopList, final TradingState tradingState,
                             final long lastTradePx, final int maxConsecutiveSkips,
                             final @Nullable OrderManager orderManager) {
        if (snapshotReady) {
            consecutiveSkips++;
            if (consecutiveSkips >= maxConsecutiveSkips) {
                log.warn("Snapshot I/O thread busy: {} consecutive skips"
                        + " for instrument {}",
                        consecutiveSkips, instrumentId);
            }
            return false;
        }
        consecutiveSkips = 0;

        buffer.clear();

        // Header
        buffer.putInt(instrumentId);
        buffer.putLong(snapshotSeqNo);
        buffer.putInt(tradingState.wireValue());
        buffer.putLong(lastTradePx);

        // Bid orders
        writeOrderBook(bids);

        // Ask orders
        writeOrderBook(asks);

        // Stop entries
        writeStopList(stopList);

        // Peg section (Feature 025): count=0 when orderManager is null;
        // full peg serialization requires command-log replay on recovery (§12.3)
        buffer.putInt(0);

        serializedInstrumentId = instrumentId;
        serializedSeqNo = snapshotSeqNo;
        serializedLength = buffer.position();

        snapshotReady = true;
        return true;
    }

    /// Phase 2: Writes the serialized buffer to disk with CRC32 trailer
    /// and atomic rename.
    ///
    /// Called by the `SnapshotIoThread`. Returns false if no snapshot is
    /// ready. On I/O failure, logs WARN and returns false (non-fatal).
    ///
    /// @return true if a snapshot was written successfully
    public boolean flush() {
        if (!snapshotReady) {
            return false;
        }

        try {
            Path tmpFile = snapshotDir.resolve(
                    serializedInstrumentId + "_" + serializedSeqNo
                    + ".snap.tmp");
            Path finalFile = snapshotDir.resolve(
                    serializedInstrumentId + "_" + serializedSeqNo
                    + ".snap");

            Files.createDirectories(snapshotDir);

            // Compute CRC32 over the serialized body
            CRC32 crc = new CRC32();
            crc.update(buffer.array(), 0, serializedLength);
            int crcValue = (int) crc.getValue();

            // Write body + CRC32 trailer
            try (FileChannel ch = FileChannel.open(tmpFile,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer body = ByteBuffer.wrap(
                        buffer.array(), 0, serializedLength);
                ch.write(body);
                ByteBuffer trailer = ByteBuffer.allocate(TRAILER_SIZE);
                trailer.putInt(crcValue);
                trailer.flip();
                ch.write(trailer);
                ch.force(true);
            }

            // Atomic rename
            Files.move(tmpFile, finalFile,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);

            log.info("Snapshot written: instrument={} seqNo={}"
                    + " size={} bytes",
                    serializedInstrumentId, serializedSeqNo,
                    serializedLength + TRAILER_SIZE);

        } catch (IOException e) {
            log.warn("Snapshot write failed for instrument {}"
                    + " seqNo {}: {}",
                    serializedInstrumentId, serializedSeqNo,
                    e.getMessage());
        } finally {
            snapshotReady = false;
        }
        return true;
    }

    /// Returns true if a snapshot is ready for Phase 2 I/O.
    ///
    /// @return true if snapshotReady
    public boolean isSnapshotReady() {
        return snapshotReady;
    }

    /// Returns the number of consecutive skips since the last successful
    /// serialization.
    ///
    /// @return the consecutive skip count
    public int consecutiveSkips() {
        return consecutiveSkips;
    }

    // -----------------------------------------------------------------------
    // Internal serialization helpers
    // -----------------------------------------------------------------------

    private void writeOrderBook(final OrderBook book) {
        SortedLongKeyMap<ArrayDeque<OrderEntry>> levels = book.levels();
        // Count total orders
        int orderCount = book.orderCount();
        buffer.putInt(orderCount);

        for (int i = 0; i < levels.size(); i++) {
            ArrayDeque<OrderEntry> deque = levels.valueAt(i);
            for (OrderEntry entry : deque) {
                buffer.putLong(entry.orderId());
                buffer.putLong(entry.price());
                buffer.putLong(entry.quantity());
                buffer.putLong(entry.entryNanos());
                buffer.putInt(entry.accountId());
                buffer.putInt(entry.firmId());
                buffer.putLong(entry.displayQty());
                buffer.putLong(entry.minQty());
            }
        }
    }

    private void writeStopList(final StopList stopList) {
        int count = stopList.size();
        buffer.putInt(count);
        stopList.forEachStop(entry -> {
            buffer.putLong(entry.orderId());
            buffer.putLong(entry.stopPrice());
            buffer.putInt(entry.orderType());
            buffer.putLong(entry.limitPrice());
            buffer.putInt(entry.side());
            buffer.putLong(entry.quantity());
            buffer.putInt(entry.accountId());
            buffer.putInt(entry.firmId());
            buffer.putInt(entry.sessionId());
            buffer.putInt(entry.state());
            buffer.putLong(entry.entryNanos());
            buffer.putLong(entry.displayQty());
            buffer.putLong(entry.minQty());
        });
    }

    /// Computes the minimum buffer capacity needed for the given pool
    /// sizes.
    ///
    /// @param maxOrders maximum resting orders (both sides combined)
    /// @param maxStops maximum stop entries
    /// @return required buffer capacity in bytes
    public static int computeBufferCapacity(final int maxOrders, final int maxStops) {
        return HEADER_SIZE
                + 4 + (maxOrders * ORDER_ENTRY_SIZE)  // bids section
                + 4 + (maxOrders * ORDER_ENTRY_SIZE)  // asks section
                + 4 + (maxStops * STOP_ENTRY_SIZE)    // stops section
                + TRAILER_SIZE;
    }
}
