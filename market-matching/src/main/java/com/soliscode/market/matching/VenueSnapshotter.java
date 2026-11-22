/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// T-0210: takes venue snapshots on the matching thread and writes them off it.
///
/// [MatchingShard] calls [#maybeSnapshot] between command batches. When the interval has passed
/// and commands have been applied since the last snapshot, the registry is serialized into a reused
/// buffer (a consistent cut: no command is in flight) and the bytes are handed to a single I/O
/// thread, which writes them to the [VenueSnapshotStore]. A snapshot still being written when the
/// next one is due is not queued behind it; the next one waits for the following batch.
///
/// Thread safety: [#maybeSnapshot] on the matching thread only; [#close] from any thread.
public final class VenueSnapshotter implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(VenueSnapshotter.class);

    private final MatchingInstruments instruments;
    private final @Nullable AdminCommandProcessor admin;
    private final VenueSnapshotStore store;
    private final long intervalNanos;
    private final SnapshotBuffer buffer = SnapshotBuffer.forWriting();
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "venue-snapshot-io");
        thread.setDaemon(true);
        return thread;
    });

    private long lastSnapshotNanos = System.nanoTime();
    private long lastSnapshotSeqNo;
    private volatile boolean writing;

    /// Creates a snapshotter.
    ///
    /// @param instrumentsArg the registry to snapshot
    /// @param adminArg the admin processor holding the fill index, or `null`
    /// @param storeArg where snapshots are written
    /// @param intervalSeconds the minimum time between snapshots (≥ 1)
    public VenueSnapshotter(final MatchingInstruments instrumentsArg, final @Nullable AdminCommandProcessor adminArg,
            final VenueSnapshotStore storeArg, final long intervalSeconds) {
        this.instruments = instrumentsArg;
        this.admin = adminArg;
        this.store = storeArg;
        this.intervalNanos = TimeUnit.SECONDS.toNanos(Math.max(1L, intervalSeconds));
    }

    /// Takes a snapshot if one is due. Matching thread, between commands.
    ///
    /// @return `true` if a snapshot was taken
    public boolean maybeSnapshot() {
        long seqNo = instruments.lastSequence();
        if (seqNo == lastSnapshotSeqNo || writing || System.nanoTime() - lastSnapshotNanos < intervalNanos) {
            return false;
        }
        snapshotNow();
        return true;
    }

    /// Takes a snapshot now. Matching thread, between commands.
    public void snapshotNow() {
        long seqNo = instruments.lastSequence();
        long started = System.nanoTime();
        VenueSnapshots.write(buffer.reset(false), seqNo, instruments, admin);
        byte[] bytes = buffer.toByteArray();
        lastSnapshotNanos = System.nanoTime();
        lastSnapshotSeqNo = seqNo;
        LOG.info("Venue snapshot at seqNo={}: {} bytes, {} instruments, serialized in {} µs",
                seqNo, bytes.length, instruments.all().length, (lastSnapshotNanos - started) / 1_000L);
        writing = true;
        io.execute(() -> {
            try {
                store.write(seqNo, bytes);
            } catch (final RuntimeException e) {
                LOG.error("Venue snapshot at seqNo={} could not be written; recovery falls back to an older"
                        + " snapshot or a full replay", seqNo, e);
            } finally {
                writing = false;
            }
        });
    }

    @Override
    public void close() {
        io.shutdown();
        try {
            if (!io.awaitTermination(10, TimeUnit.SECONDS)) {
                LOG.warn("Venue snapshot I/O did not finish within 10 s");
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
