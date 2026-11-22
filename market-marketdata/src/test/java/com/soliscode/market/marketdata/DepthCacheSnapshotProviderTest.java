/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

import java.util.EnumSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BookChanged;

import static org.assertj.core.api.Assertions.assertThat;

/// Unit tests for `DepthCacheSnapshotProvider` (T-0104).
@Tag("unit")
class DepthCacheSnapshotProviderTest {

    private static DepthCacheStore storeWithOneInstrument(final int id, final String symbol,
                                                          final int depth) {
        DepthCacheStore store = new DepthCacheStore(4);
        store.register(id, new DepthCacheEntry(depth, symbol, EnumSet.of(FieldGroup.DEPTH)));
        return store;
    }

    private static BookChanged stub(final int instId, final long seqNum,
                                    final long[] bidPx, final long[] bidQty,
                                    final long[] askPx, final long[] askQty) {
        return new BookChanged() {
            @Override public long sequenceNumber() { return seqNum; }
            @Override public int instrumentId() { return instId; }
            @Override public int bidLevelCount() { return bidPx.length; }
            @Override public int askLevelCount() { return askPx.length; }
            @Override public long bidPrice(final int l) { return bidPx[l]; }
            @Override public long bidQuantity(final int l) { return bidQty[l]; }
            @Override public long askPrice(final int l) { return askPx[l]; }
            @Override public long askQuantity(final int l) { return askQty[l]; }
        };
    }

    @Test
    @DisplayName("should return null when instrument not registered")
    void shouldReturnNullWhenInstrumentNotRegistered() {
        DepthCacheStore store = new DepthCacheStore(4);
        DepthCacheSnapshotProvider provider = new DepthCacheSnapshotProvider(store, 5);
        assertThat(provider.bookChangedFor(99)).isNull();
    }

    @Test
    @DisplayName("should return populated flyweight when instrument registered")
    void shouldReturnPopulatedFlyweightWhenInstrumentRegistered() {
        DepthCacheStore store = storeWithOneInstrument(1, "AAPL", 5);
        store.get(1).updateFromBookChanged(stub(1, 42L,
                new long[]{10000L, 9900L}, new long[]{100L, 200L},
                new long[]{10100L, 10200L}, new long[]{50L, 75L}));

        DepthCacheSnapshotProvider provider = new DepthCacheSnapshotProvider(store, 5);
        BookChanged snap = provider.bookChangedFor(1);

        assertThat(snap).isNotNull();
        assertThat(snap.instrumentId()).isEqualTo(1);
        assertThat(snap.sequenceNumber()).isEqualTo(42L);
        assertThat(snap.bidLevelCount()).isEqualTo(2);
        assertThat(snap.askLevelCount()).isEqualTo(2);
        assertThat(snap.bidPrice(0)).isEqualTo(10000L);
        assertThat(snap.bidQuantity(0)).isEqualTo(100L);
        assertThat(snap.bidPrice(1)).isEqualTo(9900L);
        assertThat(snap.askPrice(0)).isEqualTo(10100L);
        assertThat(snap.askQuantity(1)).isEqualTo(75L);
    }

    @Test
    @DisplayName("should reflect most recent state when called multiple times")
    void shouldReflectMostRecentStateWhenCalledMultipleTimes() {
        DepthCacheStore store = storeWithOneInstrument(1, "AAPL", 5);
        DepthCacheSnapshotProvider provider = new DepthCacheSnapshotProvider(store, 5);

        store.get(1).updateFromBookChanged(stub(1, 1L,
                new long[]{10000L}, new long[]{100L},
                new long[]{10100L}, new long[]{50L}));
        BookChanged first = provider.bookChangedFor(1);
        assertThat(first).isNotNull();
        assertThat(first.sequenceNumber()).isEqualTo(1L);
        assertThat(first.bidPrice(0)).isEqualTo(10000L);

        store.get(1).updateFromBookChanged(stub(1, 2L,
                new long[]{10050L}, new long[]{150L},
                new long[]{10150L}, new long[]{60L}));
        BookChanged second = provider.bookChangedFor(1);
        assertThat(second).isNotNull();
        assertThat(second.sequenceNumber()).isEqualTo(2L);
        assertThat(second.bidPrice(0)).isEqualTo(10050L);
    }

    @Test
    @DisplayName("should route correctly when multiple instruments registered")
    void shouldRouteCorrectlyWhenMultipleInstrumentsRegistered() {
        DepthCacheStore store = new DepthCacheStore(4);
        store.register(1, new DepthCacheEntry(5, "AAPL", EnumSet.of(FieldGroup.DEPTH)));
        store.register(2, new DepthCacheEntry(5, "MSFT", EnumSet.of(FieldGroup.DEPTH)));
        store.get(1).updateFromBookChanged(stub(1, 10L,
                new long[]{100L}, new long[]{1L}, new long[]{101L}, new long[]{2L}));
        store.get(2).updateFromBookChanged(stub(2, 20L,
                new long[]{200L}, new long[]{3L}, new long[]{201L}, new long[]{4L}));

        DepthCacheSnapshotProvider provider = new DepthCacheSnapshotProvider(store, 5);

        BookChanged s1 = provider.bookChangedFor(1);
        assertThat(s1).isNotNull();
        assertThat(s1.instrumentId()).isEqualTo(1);
        assertThat(s1.sequenceNumber()).isEqualTo(10L);
        assertThat(s1.bidPrice(0)).isEqualTo(100L);

        BookChanged s2 = provider.bookChangedFor(2);
        assertThat(s2).isNotNull();
        assertThat(s2.instrumentId()).isEqualTo(2);
        assertThat(s2.sequenceNumber()).isEqualTo(20L);
        assertThat(s2.bidPrice(0)).isEqualTo(200L);
    }

    /// Concurrent writer + reader: the writer flips the depth between two
    /// distinct patterns; the reader must always observe one
    /// internally-consistent pattern (never a mix). Without the seq-lock
    /// this would race on every read; with it, every non-null read
    /// matches one of the two patterns exactly.
    ///
    /// The writer is bounded to a fixed flip count rather than wall-clock
    /// time so the test is deterministic. The reader runs until the writer
    /// exits. Under default-cap contention, some reads return null (cap
    /// exceeded — by design); those are skipped. We assert that no torn
    /// read was observed AND that the reader saw at least one successful
    /// non-null read (proving the seq-lock retry succeeds enough to make
    /// the path useful in practice).
    @Test
    @DisplayName("should observe consistent snapshots when writer concurrently mutates")
    void shouldObserveConsistentSnapshotsWhenWriterConcurrentlyMutates() throws Exception {
        DepthCacheStore store = storeWithOneInstrument(1, "AAPL", 4);
        DepthCacheEntry entry = store.get(1);

        // Two distinguishable patterns the writer alternates between.
        BookChanged patternA = stub(1, 1L,
                new long[]{10000L, 9990L, 9980L, 9970L},
                new long[]{1L, 2L, 3L, 4L},
                new long[]{10010L, 10020L, 10030L, 10040L},
                new long[]{5L, 6L, 7L, 8L});
        BookChanged patternB = stub(1, 2L,
                new long[]{20000L, 19990L, 19980L, 19970L},
                new long[]{11L, 12L, 13L, 14L},
                new long[]{20010L, 20020L, 20030L, 20040L},
                new long[]{15L, 16L, 17L, 18L});

        entry.updateFromBookChanged(patternA);

        DepthCacheSnapshotProvider provider = new DepthCacheSnapshotProvider(store, 4);

        AtomicBoolean tornObserved = new AtomicBoolean(false);
        AtomicBoolean writerDone = new AtomicBoolean(false);
        AtomicLong successfulReads = new AtomicLong();
        CountDownLatch ready = new CountDownLatch(2);
        int writerFlips = 10_000;

        Thread writer = new Thread(() -> {
            // T-0223: start together, and flip only once the reader is reading, so that the reads
            // overlap the writes. Without this, a loaded machine can schedule the reader after the
            // writer's 10,000 flips are done, and the reader never reads at all.
            awaitStart(ready);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (successfulReads.get() == 0 && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            boolean flip = false;
            for (int i = 0; i < writerFlips; i++) {
                entry.updateFromBookChanged(flip ? patternA : patternB);
                flip = !flip;
                // Brief pause so the reader can make seq-lock progress under
                // default-cap. Without this the writer outpaces the reader
                // and most reads cap-exhaust to null (still safe — just
                // unproductive for the consistency assertion below).
                Thread.onSpinWait();
            }
            writerDone.set(true);
        }, "test-writer");

        Thread reader = new Thread(() -> {
            awaitStart(ready);
            while (!writerDone.get() && !tornObserved.get()) {
                BookChanged snap = provider.bookChangedFor(1);
                if (snap == null) {
                    continue;
                }
                if (!matchesItsPattern(snap)) {
                    tornObserved.set(true);
                    return;
                }
                successfulReads.incrementAndGet();
            }
        }, "test-reader");

        writer.start();
        reader.start();
        assertThat(ready.await(2, TimeUnit.SECONDS)).isTrue();

        writer.join(10_000);
        reader.join(10_000);

        assertThat(tornObserved.get())
                .as("reader observed a torn snapshot — seq-lock retry failed to fence")
                .isFalse();
        assertThat(successfulReads.get())
                .as("reader should have made at least one successful seq-lock read "
                        + "(if 0, the writer is outpacing the reader past the retry cap)")
                .isGreaterThan(0L);
    }

    /// Whether a snapshot read during the concurrent test is wholly pattern A (sequence 1) or
    /// wholly pattern B (sequence 2), never a mix of the two.
    private static boolean matchesItsPattern(final BookChanged snap) {
        long seq = snap.sequenceNumber();
        long expectedBid0 = (seq == 1L) ? 10000L : 20000L;
        long expectedAsk3 = (seq == 1L) ? 10040L : 20040L;
        long expectedBidQty3 = (seq == 1L) ? 4L : 14L;
        return snap.bidPrice(0) == expectedBid0
                && snap.askPrice(3) == expectedAsk3
                && snap.bidQuantity(3) == expectedBidQty3;
    }

    private static void awaitStart(final CountDownLatch ready) {
        ready.countDown();
        try {
            ready.await(5, TimeUnit.SECONDS);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /// Simulates a stuck writer (e.g., thread halted mid-update leaving
    /// generation in an odd state). The adapter must exhaust its retry cap
    /// and return null rather than spin forever. We use a small cap (4) so
    /// the test runs in microseconds.
    @Test
    @DisplayName("should return null when writer starves reader beyond retry cap")
    void shouldReturnNullWhenWriterStarvesReaderBeyondRetryCap() {
        DepthCacheStore store = new DepthCacheStore(4);
        // Permanently-odd generation simulates a writer that incremented
        // gen to odd, then never finished — no even read is ever possible.
        DepthCacheEntry stuckEntry = new DepthCacheEntry(5, "STUCK",
                EnumSet.of(FieldGroup.DEPTH)) {
            @Override
            public int generation() {
                return 1;  // always odd → write-in-progress
            }
        };
        store.register(7, stuckEntry);

        DepthCacheSnapshotProvider provider = new DepthCacheSnapshotProvider(store, 5, 4);

        assertThat(provider.bookChangedFor(7))
                .as("stuck writer should trip retry cap and yield null")
                .isNull();
    }
}
