/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.audit;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// T-0307 (ADR 049): writes the audit trade records of every trade, order book and RFQ, on its own
/// thread (`audit-consumer`), reading each of its sources in turn, a batch at a time.
///
/// **Durable sources** (queues on disk it tails) are read after the position the store keeps; each
/// batch's records and the position they were read up to are written together ([AuditStore#write]),
/// so a restart resumes after the position, and a replay writes nothing twice (JDBC) or at most one
/// batch's lines again (files). **The pollers' feed** ([AuditFeed]) keeps no position.
///
/// **A failed write** (a full disk, a lost database) is logged at ERROR, counted, and the same batch
/// written again after a back-off; nothing more is read from that source meanwhile, so its position
/// never passes a record not written. The feed, whose producers never wait, drops and counts while
/// the recorder is stuck.
///
/// A stop closes the sources' readers on the recorder's thread; a [#resume] and a new [#run] (a
/// lifecycle stopped and started again) open them again on the new thread, from the positions reached.
///
/// Thread safety: [#run] on one thread at a time; [#stop] and [#resume] from any.
public final class AuditTradeRecorder implements Runnable {

    private static final Logger LOG = LoggerFactory.getLogger(AuditTradeRecorder.class);
    private static final long IDLE_PARK_NANOS = TimeUnit.MILLISECONDS.toNanos(1);
    private static final long LOG_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(10);

    private final List<Reading> sources = new ArrayList<>();
    private final AuditStore store;
    private final AuditMetrics metrics;
    private final int batchSize;
    private final long backoffNanos;
    private volatile boolean running = true;
    private long lastFailureLogNanos;

    /// Creates the recorder.
    ///
    /// @param sourcesArg the sources, read in turn
    /// @param storeArg where the records and positions go
    /// @param metricsArg the counters
    /// @param batchSizeArg the most events read from a source at a time
    /// @param backoffNanosArg how long to wait before writing a failed batch again
    public AuditTradeRecorder(final List<? extends AuditSource> sourcesArg, final AuditStore storeArg,
                              final AuditMetrics metricsArg, final int batchSizeArg, final long backoffNanosArg) {
        for (final AuditSource source : sourcesArg) {
            sources.add(new Reading(source));
        }
        this.store = storeArg;
        this.metrics = metricsArg;
        this.batchSize = batchSizeArg;
        this.backoffNanos = backoffNanosArg;
    }

    /// Reads and writes until [#stop], then writes what it has read and closes the sources.
    @Override
    public void run() {
        try {
            while (running) {
                int work = pollOnce();
                if (work == 0) {
                    LockSupport.parkNanos(IDLE_PARK_NANOS);
                }
            }
            // Drain what is there, once, so that a stop loses nothing it can write.
            pollOnce();
        } finally {
            for (final Reading reading : sources) {
                reading.source.close();
                reading.begun = false;
            }
            store.close();
        }
    }

    /// One pass over the sources: each reads a batch (or writes its failed one again). For tests and
    /// for [#run].
    ///
    /// @return the events read and records written in the pass
    public int pollOnce() {
        int work = 0;
        for (final Reading reading : sources) {
            if (reading.pending.isEmpty() && !reading.pendingPosition) {
                if (waiting(reading)) {
                    continue;
                }
                if (!reading.begun) {
                    try {
                        reading.source.begin(store);
                        reading.begun = true;
                    } catch (final RuntimeException e) {
                        failed(reading, "start", e);
                        continue;
                    }
                }
                int read;
                try {
                    read = reading.source.poll(reading.pending, batchSize);
                } catch (final RuntimeException e) {
                    // A source that cannot be read (its queue gone, a corrupt entry) is tried again after
                    // the back-off; the recorder goes on with the others.
                    // What the batch read before the failure is written, with the position it reached.
                    failed(reading, "read", e);
                    reading.pendingPosition = !reading.pending.isEmpty() && reading.source.durable();
                    continue;
                }
                if (read == 0) {
                    continue;
                }
                reading.pendingPosition = reading.source.durable();
                work += read;
            }
            // A failed batch waits for its back-off; the others go on.
            flush(reading);
        }
        return work;
    }

    private boolean waiting(final Reading reading) {
        return reading.retryAtNanos != 0L && System.nanoTime() - reading.retryAtNanos < 0;
    }

    private void failed(final Reading reading, final String what, final RuntimeException e) {
        long now = System.nanoTime();
        metrics.writeFailed();
        reading.retryAtNanos = now + backoffNanos;
        if (now - lastFailureLogNanos >= LOG_INTERVAL_NANOS || lastFailureLogNanos == 0L) {
            lastFailureLogNanos = now;
            LOG.error("Audit trade records: could not {} source {} ({} pending); retrying", what,
                    reading.source.id(), reading.pending.size(), e);
        }
    }

    private boolean flush(final Reading reading) {
        if (waiting(reading)) {
            return false;
        }
        AuditSource source = reading.source;
        try {
            List<OutputPlace> places = source.outputPlaces();
            if (places != null) {
                store.writeOutput(reading.pending, places); // T-0524: the records and the shards' places together
            } else {
                store.write(reading.pending, source.durable() ? source.id() : -1, source.position());
            }
            metrics.recordsWritten(reading.pending.size());
            reading.pending.clear();
            reading.pendingPosition = false;
            reading.retryAtNanos = 0L;
            return true;
        } catch (final RuntimeException e) {
            failed(reading, "write", e);
            return false;
        }
    }

    /// Stops [#run] after its current pass.
    public void stop() {
        running = false;
    }

    /// Lets [#run] run again after a [#stop]: called before the next run's thread starts.
    public void resume() {
        running = true;
    }

    /// One source and the batch read from it but not yet written.
    private static final class Reading {
        private final AuditSource source;
        private final List<AuditRecord> pending = new ArrayList<>();
        /// A durable source's position read up to, not yet written (a batch of events none of which
        /// audit records still moves it).
        private boolean pendingPosition;
        private long retryAtNanos;
        /// Whether [AuditSource#begin] has run.
        private boolean begun;

        Reading(final AuditSource sourceArg) {
            this.source = sourceArg;
        }
    }
}
