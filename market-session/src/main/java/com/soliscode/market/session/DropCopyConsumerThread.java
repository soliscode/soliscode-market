package com.soliscode.market.session;

import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;

import quickfix.Message;
import quickfix.Session;
import quickfix.SessionNotFound;

/// Single daemon thread (T-DC) that drains all drop copy session MPSC queues in round-robin and
/// delivers `TradeCaptureReport` messages via `Session.sendToTarget`.
///
/// Only created when at least one DROP_COPY session is configured. Daemon thread — does not
/// prevent JVM shutdown.
public final class DropCopyConsumerThread implements Runnable {

    // 100 µs
    private static final long IDLE_PARK_NANOS = 100_000L;

    private final DropCopyDispatcher dispatcher;
    private volatile boolean running = true;

    private @Nullable Thread thread;

    /// Creates a consumer thread that drains queues from the given dispatcher.
    ///
    /// @param dispatcherArg the drop copy dispatcher whose session queues are drained
    public DropCopyConsumerThread(final DropCopyDispatcher dispatcherArg) {
        this.dispatcher = dispatcherArg;
    }

    /// Starts the daemon thread. Called by Spring bean lifecycle.
    public void start() {
        thread = new Thread(this, "drop-copy-consumer");
        thread.setDaemon(true);
        thread.start();
    }

    @Override
    public void run() {
        while (running) {
            boolean anyPolled = false;
            for (DropCopySessionState dc : dispatcher.allSessions()) {
                Message msg = dc.queue().poll();
                if (msg != null) {
                    try {
                        Session.sendToTarget(msg, dc.sessionId());
                    } catch (SessionNotFound e) {
                        // Session disconnected between offer() and poll().
                        // Report is in QFJ FileStore for gap-fill on reconnect.
                    }
                    anyPolled = true;
                }
            }
            if (!anyPolled) {
                LockSupport.parkNanos(IDLE_PARK_NANOS);
            }
        }
    }

    /// Signals the consumer thread to stop at the next idle opportunity.
    public void stop() {
        running = false;
    }
}
