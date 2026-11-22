/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd.admin;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// Single drain thread (`T19 md-fix-admin-writer`) that pulls drained
/// [AdminEvent] records from [AdminEventQueue], hands them to the configured
/// [AdminEventSink], and returns each record to its source pool.
///
/// Off the matching dispatch hot path entirely. Parks on an empty queue using
/// `LockSupport.parkNanos` with a short timeout so shutdown can wake it without a
/// scheduler dependency.
public final class AdminEventWriterThread implements Runnable {

    private static final long PARK_NANOS = 1_000_000L;

    private final Logger log = LoggerFactory.getLogger(AdminEventWriterThread.class);
    private final AdminEventQueue queue;
    private final AdminEventSink sink;
    private final Map<String, AdminEventPool> poolByFormatId;
    private volatile boolean running;
    private volatile @Nullable Thread worker;

    /// Creates the writer that drains the shared queue to the given sink.
    ///
    /// @param queueArg the MPSC queue this thread drains
    /// @param sinkArg  the sink that publishes drained events
    public AdminEventWriterThread(final AdminEventQueue queueArg, final AdminEventSink sinkArg) {
        this.queue = Objects.requireNonNull(queueArg, "queue");
        this.sink = Objects.requireNonNull(sinkArg, "sink");
        this.poolByFormatId = new ConcurrentHashMap<>();
    }

    /// Registers a per-plugin pool the writer should return events to after publishing.
    ///
    /// @param formatId the plugin's `formatId`
    /// @param pool     the pool owning the events emitted by that plugin's proxy
    public void registerPool(final String formatId, final AdminEventPool pool) {
        this.poolByFormatId.put(formatId, pool);
    }

    /// Starts the drain loop on a new daemon thread named `md-fix-admin-writer`.
    public void start() {
        if (running) {
            return;
        }
        running = true;
        final Thread t = new Thread(this, "md-fix-admin-writer");
        t.setDaemon(true);
        this.worker = t;
        t.start();
    }

    /// Signals shutdown and unparks the worker. Idempotent.
    public void stop() {
        running = false;
        final Thread t = worker;
        if (t != null) {
            LockSupport.unpark(t);
        }
    }

    @Override
    public void run() {
        while (running) {
            final AdminEvent event = queue.poll();
            if (event == null) {
                LockSupport.parkNanos(PARK_NANOS);
                continue;
            }
            try {
                sink.publish(event);
            } catch (final RuntimeException ex) {
                log.warn("md-fix-admin-writer: sink threw publishing event for plugin '{}'",
                        event.formatId(), ex);
            } finally {
                final AdminEventPool pool = poolByFormatId.get(event.formatId());
                if (pool != null) {
                    pool.release(event);
                }
            }
        }
    }
}
