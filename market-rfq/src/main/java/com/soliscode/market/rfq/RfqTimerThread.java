package com.soliscode.market.rfq;

import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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

    private static final Logger log = LoggerFactory.getLogger(RfqTimerThread.class);

    private final RfqTimerCommandPublisher publisher;
    private final long pollIntervalNanos;
    private volatile boolean running = true;
    private @Nullable Thread thread;

    /// Creates a timer thread polling the given publisher.
    ///
    /// @param publisherArg the timer publisher to poll
    /// @param pollIntervalMs polling interval in milliseconds (50-100 recommended)
    public RfqTimerThread(final RfqTimerCommandPublisher publisherArg, final long pollIntervalMs) {
        this.publisher = publisherArg;
        this.pollIntervalNanos = pollIntervalMs * 1_000_000L;
    }

    /// Starts the daemon timer thread.
    public void start() {
        thread = new Thread(this, "rfq-timer");
        thread.setDaemon(true);
        thread.start();
        log.info("RfqTimerThread started (poll interval {}ms)", pollIntervalNanos / 1_000_000L);
    }

    /// Stops the timer thread and waits for termination.
    public void stop() {
        running = false;
        if (thread != null) {
            thread.interrupt();
            try {
                thread.join(5000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            thread = null;
        }
        log.info("RfqTimerThread stopped");
    }

    @Override
    public void run() {
        while (running) {
            try {
                publisher.fireExpired(System.currentTimeMillis());
            } catch (Exception e) {
                log.warn("Error in RFQ timer tick", e);
            }
            LockSupport.parkNanos(pollIntervalNanos);
        }
    }
}
