package com.soliscode.market.matching;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.zip.CRC32;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.TradingState;

import static org.assertj.core.api.Assertions.assertThat;

/// Unit tests for [SnapshotWriter].
///
/// Verifies two-phase snapshot serialization: Phase 1 (serialize to
/// buffer on matching thread) and Phase 2 (flush to disk with CRC32
/// trailer and atomic rename).
@Tag("unit")
class SnapshotWriterTest {

    private Path snapshotDir;
    private SnapshotWriter snapshotWriter;

    // Pools for OrderBook and StopList construction
    private ArrayDequePool<OrderEntry> orderDequePool;
    private ArrayDequePool<StopEntry> stopDequePool;
    private StopEntryPool stopEntryPool;

    @BeforeEach
    void setUp(final @TempDir Path tempDir) {
        snapshotDir = tempDir.resolve("snapshots");
        int bufferCapacity =
                SnapshotWriter.computeBufferCapacity(100, 50);
        snapshotWriter =
                new SnapshotWriter(snapshotDir, bufferCapacity);

        orderDequePool = new ArrayDequePool<>(64, 8);
        stopDequePool = new ArrayDequePool<>(64, 8);
        stopEntryPool = new StopEntryPool(64);
    }

    @Test
    void should_createSnapshotFile_when_serializedAndFlushed() {
        OrderBook bids = createBids(1);
        OrderBook asks = createAsks(1);
        StopList stops = createEmptyStopList();

        snapshotWriter.serialize(42, 100L, bids, asks, stops,
                TradingState.CONTINUOUS, 15000L, 5);
        snapshotWriter.flush();

        Path expected = snapshotDir.resolve("42_100.snap");
        assertThat(expected).exists();
    }

    @Test
    void should_containValidCrc32_when_snapshotFileWritten()
            throws IOException {
        OrderBook bids = createBids(2);
        OrderBook asks = createAsks(1);
        StopList stops = createEmptyStopList();

        snapshotWriter.serialize(7, 200L, bids, asks, stops,
                TradingState.CONTINUOUS, 10000L, 5);
        snapshotWriter.flush();

        Path file = snapshotDir.resolve("7_200.snap");
        byte[] data = Files.readAllBytes(file);

        int bodyLen = data.length - 4;
        CRC32 crc = new CRC32();
        crc.update(data, 0, bodyLen);
        int expected = (int) crc.getValue();

        ByteBuffer trailer = ByteBuffer.wrap(data, bodyLen, 4);
        int stored = trailer.getInt();

        assertThat(stored).isEqualTo(expected);
    }

    @Test
    void should_roundTripWithSnapshotLoader_when_snapshotWritten() {
        OrderBook bids = createBids(2);
        OrderBook asks = createAsks(1);
        StopList stops = createStopListWithEntries();

        snapshotWriter.serialize(42, 300L, bids, asks, stops,
                TradingState.CONTINUOUS, 15000L, 5);
        snapshotWriter.flush();

        SnapshotLoader loader = new SnapshotLoader(snapshotDir);
        var snapshots = loader.loadAll();

        assertThat(snapshots).containsKey(42);
        SnapshotLoader.InstrumentSnapshot snap =
                Objects.requireNonNull(snapshots.get(42));
        assertThat(snap.snapshotSeqNo()).isEqualTo(300L);
        assertThat(snap.instrumentId()).isEqualTo(42);
        assertThat(snap.tradingState())
                .isEqualTo(TradingState.CONTINUOUS);
        assertThat(snap.lastTradePx()).isEqualTo(15000L);

        // Bids: 2 orders + Asks: 1 order = 3 total orders
        assertThat(snap.orders()).hasSize(3);
        assertThat(snap.stops()).hasSize(1);
    }

    @Test
    void should_skipSerialization_when_ioThreadBusy() {
        OrderBook bids = createBids(1);
        OrderBook asks = createAsks(0);
        StopList stops = createEmptyStopList();

        // First serialize succeeds and sets snapshotReady=true
        boolean first = snapshotWriter.serialize(
                1, 100L, bids, asks, stops,
                TradingState.CONTINUOUS, 0L, 5);
        assertThat(first).isTrue();
        assertThat(snapshotWriter.isSnapshotReady()).isTrue();

        // Second serialize is skipped because I/O thread has not
        // consumed the first snapshot (snapshotReady still true)
        boolean second = snapshotWriter.serialize(
                1, 101L, bids, asks, stops,
                TradingState.CONTINUOUS, 0L, 5);
        assertThat(second).isFalse();
        assertThat(snapshotWriter.consecutiveSkips()).isEqualTo(1);
    }

    // -----------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------

    private OrderBook createBids(final int orderCount) {
        OrderBook book = new OrderBook(
                64, orderDequePool, true);
        for (int i = 0; i < orderCount; i++) {
            OrderEntry entry = new OrderEntry()
                    .orderId(1000L + i)
                    .price(10050L - i * 10L)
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

    private OrderBook createAsks(final int orderCount) {
        OrderBook book = new OrderBook(
                64, orderDequePool, false);
        for (int i = 0; i < orderCount; i++) {
            OrderEntry entry = new OrderEntry()
                    .orderId(2000L + i)
                    .price(10060L + i * 10L)
                    .quantity(200L + i)
                    .entryNanos(2_000_000L + i)
                    .accountId(2)
                    .firmId(2)
                    .displayQty(0L)
                    .minQty(0L);
            book.insert(entry);
        }
        return book;
    }

    private StopList createEmptyStopList() {
        return new StopList(
                32, 64, stopEntryPool, stopDequePool, 10);
    }

    private StopList createStopListWithEntries() {
        StopList list = new StopList(
                32, 64, stopEntryPool, stopDequePool, 10);
        StopEntry entry = list.claim();
        if (entry != null) {
            entry.orderId(5000L)
                    .stopPrice(9500L)
                    .orderType(4)
                    .limitPrice(0L)
                    .side(0)
                    .quantity(50L)
                    .accountId(3)
                    .firmId(3)
                    .sessionId(1)
                    .state(StopEntry.RESTING)
                    .entryNanos(3_000_000L)
                    .displayQty(0L)
                    .minQty(0L);
            list.add(entry);
        }
        return list;
    }
}
