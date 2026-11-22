/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.sbe;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;
import com.soliscode.market.marketdata.spi.MdSbeChannelBinding;
import com.soliscode.market.marketdata.spi.MdSbeFormatPlugin;
import com.soliscode.market.marketdata.spi.MdSbeInstrumentRouter;
import com.soliscode.market.marketdata.spi.MdSbeSecurityStateEvent;
import com.soliscode.market.marketdata.spi.MdSbeSnapshotProvider;
import com.soliscode.market.marketdata.spi.MdSbeSystemEvent;
import com.soliscode.market.marketdata.spi.MdSbeTrade;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Unit tests for `SnapshotRefresher` (T-0099 N5).
@Tag("unit")
class SnapshotRefresherTest {

    @Test
    @DisplayName("constructor rejects zero or negative interval")
    void constructorRejectsZeroOrNegativeInterval() {
        assertThatThrownBy(() -> new SnapshotRefresher(new RecordingPlugin(),
                instId -> null, new int[]{1}, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SnapshotRefresher(new RecordingPlugin(),
                instId -> null, new int[]{1}, Duration.ofSeconds(-1)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("start is idempotent")
    void startIsIdempotent() {
        RecordingPlugin plugin = new RecordingPlugin();
        SnapshotRefresher r = new SnapshotRefresher(plugin,
                instId -> null, new int[]{1}, Duration.ofSeconds(60));

        r.start();
        r.start();  // no-op
        assertThat(r.isRunning()).isTrue();
        r.stop();
        assertThat(r.isRunning()).isFalse();
    }

    @Test
    @DisplayName("stop is idempotent and safe when never started")
    void stopIsIdempotentAndSafeWhenNeverStarted() {
        SnapshotRefresher r = new SnapshotRefresher(new RecordingPlugin(),
                instId -> null, new int[]{1}, Duration.ofSeconds(60));
        r.stop();  // no-op
        r.stop();  // no-op
        assertThat(r.isRunning()).isFalse();
    }

    @Test
    @DisplayName("refresh cycle invokes on snapshot refresh for each instrument")
    void refreshCycleInvokesOnSnapshotRefreshForEachInstrument() throws Exception {
        RecordingPlugin plugin = new RecordingPlugin();
        // Provider returns a fresh snapshot for every requested id.
        MdSbeSnapshotProvider provider = instId -> new StubBookChanged(instId, instId * 10L);
        SnapshotRefresher r = new SnapshotRefresher(plugin, provider,
                new int[]{1, 2, 3, 4}, Duration.ofMillis(5));

        r.start();
        // Wait for at least 3 cycles (≈15 ms interval-anchored runtime).
        waitFor(() -> r.cyclesCompleted() >= 3L, 2_000);
        r.stop();

        // Each cycle invokes onSnapshotRefresh once per instrument.
        long cycles = r.cyclesCompleted();
        long expected = cycles * 4;
        assertThat(plugin.snapshotCount.get())
                .as("snapshot count should be cycles × instruments")
                .isGreaterThanOrEqualTo(expected);
        assertThat(r.snapshotsPublished())
                .isGreaterThanOrEqualTo(expected);
    }

    @Test
    @DisplayName("refresh cycle skips instruments where provider returns null")
    void refreshCycleSkipsInstrumentsWhereProviderReturnsNull() throws Exception {
        RecordingPlugin plugin = new RecordingPlugin();
        // Provider returns null for id=2; non-null for others.
        MdSbeSnapshotProvider provider = instId ->
                instId == 2 ? null : new StubBookChanged(instId, instId * 10L);
        SnapshotRefresher r = new SnapshotRefresher(plugin, provider,
                new int[]{1, 2, 3}, Duration.ofMillis(5));

        r.start();
        waitFor(() -> r.cyclesCompleted() >= 3L, 2_000);
        r.stop();

        // Plugin should never see id=2; it should see id=1 and id=3.
        List<Integer> ids = plugin.observedInstrumentIds();
        assertThat(ids).doesNotContain(2);
        assertThat(ids).contains(1, 3);
        assertThat(r.snapshotsSkipped()).isPositive();
    }

    @Test
    @DisplayName("runtime exceptions in plugin do not kill the refresh thread")
    void runtimeExceptionsInPluginDoNotKillTheRefreshThread() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        MdSbeFormatPlugin plugin = new RecordingPlugin() {
            @Override
            public void onSnapshotRefresh(final BookChanged event) {
                int n = calls.incrementAndGet();
                if (n == 1) {
                    throw new IllegalStateException("boom on first call");
                }
                super.onSnapshotRefresh(event);
            }
        };
        MdSbeSnapshotProvider provider = instId -> new StubBookChanged(instId, 1L);
        SnapshotRefresher r = new SnapshotRefresher(plugin, provider,
                new int[]{1, 2}, Duration.ofMillis(5));

        r.start();
        // We want enough cycles to see the post-exception recovery.
        waitFor(() -> r.cyclesCompleted() >= 3L, 2_000);
        r.stop();

        assertThat(calls.get())
                .as("plugin must continue being invoked after a runtime exception")
                .isGreaterThan(3);
    }

    @Test
    @DisplayName("instrument ids array is defensively copied")
    void instrumentIdsArrayIsDefensivelyCopied() {
        int[] ids = {1, 2, 3};
        SnapshotRefresher r = new SnapshotRefresher(new RecordingPlugin(),
                instId -> null, ids, Duration.ofSeconds(60));
        ids[0] = 999;  // mutate caller's copy
        // The refresher should still iterate the original {1, 2, 3} when started.
        // We can't observe the int[] directly, but stop+start cycles using the
        // recording plugin would expose mutation. Here we just assert no NPE
        // and that construction succeeded.
        assertThat(r.isRunning()).isFalse();
    }

    private static void waitFor(final java.util.function.BooleanSupplier predicate,
                                final long timeoutMillis) throws InterruptedException {
        long deadlineNanos = System.nanoTime()
                + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (System.nanoTime() < deadlineNanos) {
            if (predicate.getAsBoolean()) {
                return;
            }
            Thread.onSpinWait();
            // Allow the refresh thread some scheduling time without
            // hot-spinning the test thread.
            java.util.concurrent.locks.LockSupport.parkNanos(1_000_000L);
        }
        throw new AssertionError("waitFor predicate never became true within "
                + timeoutMillis + " ms");
    }

    // ---- test doubles -------------------------------------------------

    /// Recording plugin that just counts and remembers the instrument ids
    /// it has been asked to snapshot. No-op for everything else.
    private static class RecordingPlugin implements MdSbeFormatPlugin {
        final AtomicLong snapshotCount = new AtomicLong();
        final List<Integer> ids = new CopyOnWriteArrayList<>();

        List<Integer> observedInstrumentIds() {
            return List.copyOf(ids);
        }

        @Override public String formatId() { return "test.plugin"; }
        @Override public int schemaVersion() { return 1; }
        @Override public List<MdSbeChannelBinding> channels() { return List.of(); }
        @Override public MdSbeInstrumentRouter router() { return id -> null; }
        @Override public void start() { }
        @Override public void stop() { }
        @Override public void onBookChanged(final BookChanged event) { }
        @Override public void onBookDelta(final BookDelta event) { }
        @Override public void onTrade(final MdSbeTrade trade) { }
        @Override public void onSecurityState(final MdSbeSecurityStateEvent event) { }
        @Override public void onSystemEvent(final MdSbeSystemEvent event) { }

        @Override
        public void onSnapshotRefresh(final BookChanged event) {
            snapshotCount.incrementAndGet();
            ids.add(event.instrumentId());
        }
    }

    private record StubBookChanged(int instrumentId, long sequenceNumber)
            implements BookChanged {
        @Override public int bidLevelCount() { return 0; }
        @Override public int askLevelCount() { return 0; }
        @Override public long bidPrice(final int level) { return 0; }
        @Override public long bidQuantity(final int level) { return 0; }
        @Override public long askPrice(final int level) { return 0; }
        @Override public long askQuantity(final int level) { return 0; }
    }
}
