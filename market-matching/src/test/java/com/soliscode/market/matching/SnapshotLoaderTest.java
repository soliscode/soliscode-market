package com.soliscode.market.matching;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.TradingState;

import static org.assertj.core.api.Assertions.assertThat;

/// Unit tests for [SnapshotLoader].
///
/// Verifies snapshot discovery, CRC32 validation, fallback on
/// corruption, and multi-instrument loading.
@Tag("unit")
class SnapshotLoaderTest {

    private Path tempDir;
    private Path snapshotDir;
    private ArrayDequePool<OrderEntry> orderDequePool;
    private ArrayDequePool<StopEntry> stopDequePool;
    private StopEntryPool stopEntryPool;

    @BeforeEach
    void setUp(final @TempDir Path tempDirArg) {
        this.tempDir = tempDirArg;
        snapshotDir = tempDirArg.resolve("snapshots");
        orderDequePool = new ArrayDequePool<>(64, 8);
        stopDequePool = new ArrayDequePool<>(64, 8);
        stopEntryPool = new StopEntryPool(64);
    }

    @Test
    void should_returnEmptyMap_when_noSnapshots()
            throws IOException {
        Files.createDirectories(snapshotDir);
        SnapshotLoader loader = new SnapshotLoader(snapshotDir);
        assertThat(loader.loadAll()).isEmpty();
    }

    @Test
    void should_loadCorrectly_when_singleSnapshot() {
        writeSnapshot(42, 100L, 2, 1, 0);

        SnapshotLoader loader = new SnapshotLoader(snapshotDir);
        var result = loader.loadAll();

        assertThat(result).containsKey(42);
        SnapshotLoader.InstrumentSnapshot snap =
                Objects.requireNonNull(result.get(42));
        assertThat(snap.snapshotSeqNo()).isEqualTo(100L);
        assertThat(snap.instrumentId()).isEqualTo(42);
        assertThat(snap.tradingState())
                .isEqualTo(TradingState.CONTINUOUS);
        // 2 bids + 1 ask = 3 orders
        assertThat(snap.orders()).hasSize(3);
        assertThat(snap.stops()).isEmpty();
    }

    @Test
    void should_selectHighestSeqNo_when_multipleVersions() {
        writeSnapshot(42, 100L, 1, 0, 0);
        writeSnapshot(42, 200L, 1, 0, 0);
        writeSnapshot(42, 150L, 1, 0, 0);

        SnapshotLoader loader = new SnapshotLoader(snapshotDir);
        var result = loader.loadAll();

        assertThat(result).containsKey(42);
        assertThat(Objects.requireNonNull(result.get(42)).snapshotSeqNo()).isEqualTo(200L);
    }

    @Test
    void should_skipCorruptAndFallback_when_crcInvalid()
            throws IOException {
        // Write a valid older snapshot
        writeSnapshot(42, 100L, 1, 0, 0);
        // Write a newer snapshot then corrupt its CRC
        writeSnapshot(42, 200L, 1, 0, 0);
        corruptCrc(snapshotDir.resolve("42_200.snap"));

        SnapshotLoader loader = new SnapshotLoader(snapshotDir);
        var result = loader.loadAll();

        assertThat(result).containsKey(42);
        // Falls back to the older valid snapshot
        assertThat(Objects.requireNonNull(result.get(42)).snapshotSeqNo()).isEqualTo(100L);
    }

    @Test
    void should_returnEmptyMap_when_directoryDoesNotExist() {
        Path nonExistent = tempDir.resolve("does-not-exist");
        SnapshotLoader loader = new SnapshotLoader(nonExistent);
        assertThat(loader.loadAll()).isEmpty();
    }

    @Test
    void should_loadEachInstrument_when_multipleInstruments() {
        writeSnapshot(1, 50L, 1, 1, 0);
        writeSnapshot(2, 75L, 2, 0, 1);

        SnapshotLoader loader = new SnapshotLoader(snapshotDir);
        Map<Integer, SnapshotLoader.InstrumentSnapshot> result =
                loader.loadAll();

        assertThat(result).hasSize(2);
        assertThat(result).containsKey(1);
        assertThat(result).containsKey(2);
        assertThat(Objects.requireNonNull(result.get(1)).snapshotSeqNo()).isEqualTo(50L);
        assertThat(Objects.requireNonNull(result.get(2)).snapshotSeqNo()).isEqualTo(75L);
        // instrument 2: 2 bids + 0 asks = 2 orders, 1 stop
        assertThat(Objects.requireNonNull(result.get(2)).orders()).hasSize(2);
        assertThat(Objects.requireNonNull(result.get(2)).stops()).hasSize(1);
    }

    // -----------------------------------------------------------------
    // Helpers — write snapshots using SnapshotWriter
    // -----------------------------------------------------------------

    private void writeSnapshot(final int instrumentId, final long seqNo,
                               final int bidCount, final int askCount,
                               final int stopCount) {
        int bufferCapacity =
                SnapshotWriter.computeBufferCapacity(200, 100);
        SnapshotWriter writer =
                new SnapshotWriter(snapshotDir, bufferCapacity);

        OrderBook bids = createBook(bidCount, true, 1000L);
        OrderBook asks = createBook(askCount, false, 2000L);
        StopList stops = createStopList(stopCount);

        writer.serialize(instrumentId, seqNo, bids, asks, stops,
                TradingState.CONTINUOUS, 15000L, 5);
        writer.flush();
    }

    private OrderBook createBook(final int count, final boolean inverted,
                                 final long baseOrderId) {
        OrderBook book = new OrderBook(
                64, orderDequePool, inverted);
        for (int i = 0; i < count; i++) {
            OrderEntry entry = new OrderEntry()
                    .orderId(baseOrderId + i)
                    .price(10050L + (inverted ? -i * 10L : i * 10L))
                    .quantity(100L + i)
                    .entryNanos(1_000_000L + i)
                    .accountId(1)
                    .firmId(1)
                    .displayQty(0L)
                    .minQty(0L);
            book.insert(entry);
        }
        return book;
    }

    private StopList createStopList(final int count) {
        StopList list = new StopList(
                32, 64, stopEntryPool, stopDequePool, 10);
        for (int i = 0; i < count; i++) {
            StopEntry entry = list.claim();
            if (entry != null) {
                entry.orderId(5000L + i)
                        .stopPrice(9500L + i * 100L)
                        .orderType(4)
                        .limitPrice(0L)
                        .side(0)
                        .quantity(50L + i)
                        .accountId(3)
                        .firmId(3)
                        .sessionId(1)
                        .state(StopEntry.RESTING)
                        .entryNanos(3_000_000L + i)
                        .displayQty(0L)
                        .minQty(0L);
                list.add(entry);
            }
        }
        return list;
    }

    private static void corruptCrc(final Path snapshotFile)
            throws IOException {
        byte[] data = Files.readAllBytes(snapshotFile);
        // Flip a bit in the last 4 bytes (CRC32 trailer)
        data[data.length - 1] ^= 0xFF;
        Files.write(snapshotFile, data);
    }
}
