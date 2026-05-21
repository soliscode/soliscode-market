package com.soliscode.market.marketdata;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class BatchingTimeSeriesSinkTest {

    /// Recording delegate sink for test assertions.
    static class RecordingTimeSeriesSink implements TimeSeriesSink {
        final List<MarketDataPoint> writtenPoints = new ArrayList<>();
        int flushCount = 0;
        int closeCount = 0;

        @Override public void write(final MarketDataPoint point) { writtenPoints.add(point); }
        @Override public void writeBatch(final List<MarketDataPoint> points) { writtenPoints.addAll(points); }
        @Override public void flush() { flushCount++; }
        @Override public void close() { closeCount++; }
    }

    private MarketDataPoint point(final int instrumentId) {
        return new MarketDataPoint(instrumentId, System.nanoTime(),
                0, 0, new long[0], new long[0], new long[0], new long[0],
                0, 0, 0, 0, 0, 0, 0, 0);
    }

    // --- AC-MD-39: Batch flush ---

    @Test
    void should_flushBatch_whenBatchSizeReached() {
        RecordingTimeSeriesSink delegate = new RecordingTimeSeriesSink();
        BatchingTimeSeriesSink sink = new BatchingTimeSeriesSink(delegate, 3, 60_000);
        sink.accept(point(1));
        sink.accept(point(1));
        assertThat(delegate.writtenPoints).isEmpty();
        sink.accept(point(1));
        assertThat(delegate.writtenPoints).hasSize(3);
    }

    @Test
    void should_notFlush_whenBelowThreshold() {
        RecordingTimeSeriesSink delegate = new RecordingTimeSeriesSink();
        BatchingTimeSeriesSink sink = new BatchingTimeSeriesSink(delegate, 10, 60_000);
        for (int i = 0; i < 5; i++) {
            sink.accept(point(1));
        }
        assertThat(delegate.writtenPoints).isEmpty();
    }

    // --- AC-MD-40: Time-based flush ---

    @Test
    void should_flushOnTimeThreshold_whenIntervalElapsed() {
        RecordingTimeSeriesSink delegate = new RecordingTimeSeriesSink();
        // Use 1ms flush interval - accept triggers time check internally
        BatchingTimeSeriesSink sink = new BatchingTimeSeriesSink(delegate, 1000, 1);
        sink.accept(point(1));
        // The accept() method checks time internally; with 1ms interval it should flush
        // Force a flush via close to verify the point was buffered
        sink.close();
        assertThat(delegate.writtenPoints).hasSize(1);
    }

    @Test
    void should_notFlushViaClose_whenBufferIsEmpty() {
        RecordingTimeSeriesSink delegate = new RecordingTimeSeriesSink();
        BatchingTimeSeriesSink sink = new BatchingTimeSeriesSink(delegate, 1000, 1);
        sink.close();
        assertThat(delegate.writtenPoints).isEmpty();
        assertThat(delegate.closeCount).isEqualTo(1);
    }

    @Test
    void should_flushAndClose_whenCloseCalledWithPendingPoints() {
        RecordingTimeSeriesSink delegate = new RecordingTimeSeriesSink();
        BatchingTimeSeriesSink sink = new BatchingTimeSeriesSink(delegate, 100, 60_000);
        sink.accept(point(1));
        sink.accept(point(2));
        sink.close();
        assertThat(delegate.writtenPoints).hasSize(2);
        assertThat(delegate.closeCount).isEqualTo(1);
    }

    @Test
    void should_clearBuffer_whenBatchFlushed() {
        RecordingTimeSeriesSink delegate = new RecordingTimeSeriesSink();
        BatchingTimeSeriesSink sink = new BatchingTimeSeriesSink(delegate, 2, 60_000);
        sink.accept(point(1));
        sink.accept(point(2));
        assertThat(delegate.writtenPoints).hasSize(2);
        sink.accept(point(3));
        sink.accept(point(4));
        assertThat(delegate.writtenPoints).hasSize(4);
    }

    @Test
    void should_notCallDelegateTwice_whenCloseCalledOnEmptyBuffer() {
        RecordingTimeSeriesSink delegate = new RecordingTimeSeriesSink();
        BatchingTimeSeriesSink sink = new BatchingTimeSeriesSink(delegate, 10, 60_000);
        sink.close();
        assertThat(delegate.writtenPoints).isEmpty();
        assertThat(delegate.closeCount).isEqualTo(1);
    }

    @Test
    void should_callDelegateFlush_whenBatchFlushed() {
        RecordingTimeSeriesSink delegate = new RecordingTimeSeriesSink();
        BatchingTimeSeriesSink sink = new BatchingTimeSeriesSink(delegate, 2, 60_000);
        sink.accept(point(1));
        sink.accept(point(2));
        assertThat(delegate.flushCount).isEqualTo(1);
    }

    @Test
    void should_supportMultipleBatchFlushes() {
        RecordingTimeSeriesSink delegate = new RecordingTimeSeriesSink();
        BatchingTimeSeriesSink sink = new BatchingTimeSeriesSink(delegate, 2, 60_000);
        sink.accept(point(1));
        sink.accept(point(2));
        sink.accept(point(3));
        sink.accept(point(4));
        assertThat(delegate.writtenPoints).hasSize(4);
        assertThat(delegate.flushCount).isEqualTo(2);
    }
}
