/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import org.jctools.queues.SpscArrayQueue;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Drives [SinkThread]: points queued while it runs reach the sink, and on stop it drains what is
/// left and closes the sink.
@Tag("integration")
final class SinkThreadTest {

    @Test
    void pointsQueuedWhileRunningReachTheSinkAndStopClosesIt() throws InterruptedException {
        final SpscArrayQueue<MarketDataPoint> queue = new SpscArrayQueue<>(16);
        final RecordingSink delegate = new RecordingSink();
        final SinkThread sinkThread = new SinkThread(queue, new BatchingTimeSeriesSink(delegate, 1, 60_000));
        final Thread thread = new Thread(sinkThread, "test-sink-thread");
        thread.start();
        try {
            queue.offer(point(1));
            queue.offer(point(2));
            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (delegate.written.size() < 2 && System.nanoTime() < deadline) {
                pause(1);
            }
            assertThat(delegate.written).extracting(MarketDataPoint::instrumentId).containsExactly(1L, 2L);
            assertThat(delegate.closes.get()).as("still running").isZero();
        } finally {
            sinkThread.stop();
            thread.join(5_000);
        }
        assertThat(thread.isAlive()).isFalse();
        assertThat(delegate.closes.get()).isEqualTo(1);
    }

    @Test
    void stopDrainsWhatIsStillQueuedBeforeClosing() {
        final SpscArrayQueue<MarketDataPoint> queue = new SpscArrayQueue<>(16);
        final RecordingSink delegate = new RecordingSink();
        final SinkThread sinkThread = new SinkThread(queue, new BatchingTimeSeriesSink(delegate, 10, 60_000));
        queue.offer(point(7));
        queue.offer(point(8));
        queue.offer(point(9));

        sinkThread.stop();
        sinkThread.run();

        assertThat(queue.isEmpty()).isTrue();
        assertThat(delegate.written).extracting(MarketDataPoint::instrumentId).containsExactly(7L, 8L, 9L);
        assertThat(delegate.closes.get()).isEqualTo(1);
    }

    private static MarketDataPoint point(final int instrumentId) {
        return new MarketDataPoint(instrumentId, System.nanoTime(),
                0, 0, new long[0], new long[0], new long[0], new long[0],
                0, 0, 0, 0, 0, 0, 0, 0);
    }

    /// Thread-safe recording delegate.
    private static final class RecordingSink implements TimeSeriesSink {
        final List<MarketDataPoint> written = new CopyOnWriteArrayList<>();
        final AtomicInteger closes = new AtomicInteger();

        @Override public void write(final MarketDataPoint point) { written.add(point); }
        @Override public void writeBatch(final List<MarketDataPoint> points) { written.addAll(points); }
        @Override public void flush() { /* nothing buffered */ }
        @Override public void close() { closes.incrementAndGet(); }
    }

    /// Waits `millis` milliseconds (parks; a spurious wake-up parks again).
    private static void pause(final long millis) {
        final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        for (long left = deadline - System.nanoTime(); left > 0L; left = deadline - System.nanoTime()) {
            LockSupport.parkNanos(left);
        }
    }
}
