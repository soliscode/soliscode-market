/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.VenueClock;

/// Dedicated daemon thread that periodically fires expired RFQ timers.
///
/// Calls `RfqTimerCommandPublisher.fireExpired(long)` every
/// `pollIntervalMs` milliseconds. Fired timer entries become synthetic
/// `RfqCommand` frames submitted to the engine's inbound MPSC queue,
/// where the single-threaded `RfqEngine` processes them on its next
/// drain iteration.
///
/// Thread safety: the publisher's [java.util.concurrent.PriorityBlockingQueue]
/// is thread-safe. The MPSC inbound transport accepts multiple producers.
/// No additional synchronization is needed.
public final class RfqTimerThread implements Runnable {

    private static final Logger LOG = LoggerFactory.getLogger(RfqTimerThread.class);

    private final RfqTimerCommandPublisher publisher;
    private final long pollIntervalNanos;
    /// T-0304: the most timers fired per tick (`market.rfq.timer-batch-size`).
    private final int timerBatchSize;
    /// T-0304: the most quote expiries fired per tick (`market.rfq.expiry-batch-size`).
    private final int expiryBatchSize;
    private volatile boolean running = true;
    private @Nullable Thread thread;

    /// The venue clock (T-0218).
    private final VenueClock clock;

    /// Creates a timer thread polling the given publisher.
    ///
    /// @param publisherArg the timer publisher to poll
    /// @param pollIntervalMs polling interval in milliseconds (50-100 recommended)
    public RfqTimerThread(final RfqTimerCommandPublisher publisherArg, final long pollIntervalMs) {
        this(publisherArg, pollIntervalMs, VenueClock.SYSTEM);
    }

    /// As the constructor without a clock, on the given venue clock (T-0218).
    ///
    /// @param publisherArg see the constructor without a clock
    /// @param pollIntervalMs see the constructor without a clock
    /// @param clockArg the venue clock
    public RfqTimerThread(final RfqTimerCommandPublisher publisherArg, final long pollIntervalMs,
            final VenueClock clockArg) {
        this(publisherArg, pollIntervalMs, clockArg, Integer.MAX_VALUE, Integer.MAX_VALUE);
    }

    /// As the constructor with a clock, firing at most `timerBatchSizeArg` timers and at most
    /// `expiryBatchSizeArg` quote expiries per tick (T-0304); the rest fire on the next ticks.
    ///
    /// @param publisherArg see the constructor without a clock
    /// @param pollIntervalMs see the constructor without a clock
    /// @param clockArg the venue clock
    /// @param timerBatchSizeArg the most timers fired per tick; at least 1
    /// @param expiryBatchSizeArg the most quote expiries fired per tick; at least 1
    public RfqTimerThread(final RfqTimerCommandPublisher publisherArg, final long pollIntervalMs,
            final VenueClock clockArg, final int timerBatchSizeArg, final int expiryBatchSizeArg) {
        this.publisher = publisherArg;
        this.pollIntervalNanos = pollIntervalMs * 1_000_000L;
        this.clock = clockArg;
        this.timerBatchSize = Math.max(1, timerBatchSizeArg);
        this.expiryBatchSize = Math.max(1, expiryBatchSizeArg);
    }

    /// Starts the daemon timer thread.
    public void start() {
        thread = new Thread(this, "rfq-timer");
        thread.setDaemon(true);
        thread.start();
        LOG.info("RfqTimerThread started (poll interval {}ms)", pollIntervalNanos / 1_000_000L);
    }

    /// Stops the timer thread and waits for termination.
    public void stop() {
        running = false;
        if (thread != null) {
            thread.interrupt();
            try {
                thread.join(5000);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            thread = null;
        }
        LOG.info("RfqTimerThread stopped");
    }

    @Override
    public void run() {
        while (running) {
            try {
                publisher.fireExpired(clock.millis(), timerBatchSize, expiryBatchSize);
            } catch (final Exception e) {
                LOG.warn("Error in RFQ timer tick", e);
            }
            LockSupport.parkNanos(pollIntervalNanos);
        }
    }
}
