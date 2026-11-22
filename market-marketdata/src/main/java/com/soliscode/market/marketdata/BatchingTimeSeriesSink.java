/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

import java.util.ArrayList;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.RealTime;

/// Wraps any TimeSeriesSink. Accumulates MarketDataPoint instances in a buffer.
/// Flushes on count threshold (batch-size) or time threshold (flush-interval-ms).
/// Runs on the sink thread.
public class BatchingTimeSeriesSink {

    private static final Logger LOG = LoggerFactory.getLogger(BatchingTimeSeriesSink.class);

    private final TimeSeriesSink delegate;
    private final int batchSize;
    private final long flushIntervalMs;
    private final List<MarketDataPoint> buffer;
    private long lastFlushMs;

    /// Creates a batching wrapper around the given sink.
    ///
    /// @param delegateArg the underlying sink to flush batches to
    /// @param batchSizeArg number of points to accumulate before flushing
    /// @param flushIntervalMsArg maximum time between flushes in milliseconds
    public BatchingTimeSeriesSink(final TimeSeriesSink delegateArg, final int batchSizeArg,
                                  final long flushIntervalMsArg) {
        this.delegate = delegateArg;
        this.batchSize = batchSizeArg;
        this.flushIntervalMs = flushIntervalMsArg;
        this.buffer = new ArrayList<>(batchSizeArg);
        this.lastFlushMs = RealTime.millis();
    }

    /// Accumulates a point; flushes if batch-size threshold is reached.
    ///
    /// @param point the data point to buffer
    public void accept(final MarketDataPoint point) {
        buffer.add(point);
        if (buffer.size()
            >= batchSize) {
            flush();
        } else {
            long now = RealTime.millis();
            if (now - lastFlushMs >= flushIntervalMs) {
                flush();
            }
        }
    }

    /// Flushes accumulated points to the delegate sink.
    public void flush() {
        if (buffer.isEmpty()) {
            return;
        }
        try {
            delegate.writeBatch(buffer);
            delegate.flush();
        } catch (final Exception e) {
            LOG.error("BatchingTimeSeriesSink flush failed", e);
        } finally {
            buffer.clear();
            lastFlushMs = RealTime.millis();
        }
    }

    /// Final flush and close.
    public void close() {
        flush();
        delegate.close();
    }
}
