/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

import org.jctools.queues.SpscArrayQueue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.PollIdle;

/// Dedicated thread draining the SPSC queue between the market-data thread and BatchingTimeSeriesSink.
///
/// Delegates batch writes to the wrapped sink.
public class SinkThread implements Runnable {

    @SuppressWarnings("UnusedVariable") // logger reserved for sink-error reporting
    private static final Logger LOG = LoggerFactory.getLogger(SinkThread.class);

    private final SpscArrayQueue<MarketDataPoint> queue;
    private final BatchingTimeSeriesSink sink;
    private volatile boolean running = true;

    /// Creates a sink thread draining the given queue into the sink.
    ///
    /// @param queueArg the SPSC queue to drain
    /// @param sinkArg the batching sink to write to
    public SinkThread(final SpscArrayQueue<MarketDataPoint> queueArg, final BatchingTimeSeriesSink sinkArg) {
        this.queue = queueArg;
        this.sink = sinkArg;
    }

    @Override
    public void run() {
        final PollIdle.Idler idler = PollIdle.newIdler();
        while (running) {
            MarketDataPoint point = queue.poll();
            if (point != null) {
                sink.accept(point);
                idler.idle(1);
            } else {
                idler.idle(0);
            }
        }
        // Drain remaining on shutdown
        MarketDataPoint point;
        while ((point = queue.poll())
            != null) {
            sink.accept(point);
        }
        sink.close();
    }

    /// Signals this thread to stop after draining remaining items.
    public void stop() {
        running = false;
    }
}
