/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.session.artiogen.builder.TradeCaptureReportEncoder;

/// Single daemon thread (T-DC) that drains all drop copy session MPSC queues in round-robin and
/// delivers `TradeCaptureReport` messages via Artio `Session.trySend`.
///
/// Only created when at least one DROP_COPY session is configured. Daemon thread — does not
/// prevent JVM shutdown.
///
/// T-0129 slice 4c2g — migrated from QFJ `Session.sendToTarget` to
/// Artio `Session.trySend(encoder)`. The consumer thread builds the
/// `TradeCaptureReportEncoder` from the queued [DropCopyTradeRecord]
/// using [ArtioTradeCaptureReportBuilder]. Building on the consumer
/// thread is required because Artio encoders carry their own backing
/// buffer and are not safe to publish across threads.
public final class DropCopyConsumerThread implements Runnable {

    private static final Logger LOG = LoggerFactory.getLogger(DropCopyConsumerThread.class);

    // 100 µs
    private static final long IDLE_PARK_NANOS = 100_000L;

    private final DropCopyDispatcher dispatcher;
    private final ArtioTradeCaptureReportBuilder builder;
    private volatile boolean running = true;

    private @Nullable Thread thread;

    /// Creates a consumer thread that drains queues from the given dispatcher and
    /// uses the given builder to produce Artio `TradeCaptureReportEncoder`s.
    ///
    /// @param dispatcherArg the drop copy dispatcher whose session queues are drained
    /// @param builderArg the Artio-side TCR encoder builder
    public DropCopyConsumerThread(final DropCopyDispatcher dispatcherArg,
                                  final ArtioTradeCaptureReportBuilder builderArg) {
        this.dispatcher = dispatcherArg;
        this.builder = builderArg;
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
            if (!drainOnce()) {
                LockSupport.parkNanos(IDLE_PARK_NANOS);
            }
        }
    }

    /// One round of the drain: at most one record sent (or dropped) per connected subscription.
    ///
    /// @return whether any record was taken off a queue
    boolean drainOnce() {
        boolean anyPolled = false;
        for (final DropCopySessionState dc : dispatcher.allSessions()) {
            if (drain(dc)) {
                anyPolled = true;
            }
        }
        return anyPolled;
    }

    /// Sends the subscription's oldest record, if it is connected and has one.
    ///
    /// @return whether the record was taken off its queue (sent, or dropped as unbuildable)
    private boolean drain(final DropCopySessionState dc) {
        // Disconnected (transient drop, awaiting reconnect): leave the
        // record queued so it is replayed once the client rebinds
        // (AC-DC-06). Never trySend on a stale/recycled session.
        // T-0307: a held subscription has no session before its first logon.
        final var dcSession = dc.session();
        if (!dc.connected() || dcSession == null) {
            return false;
        }
        // Peek, not poll: only remove the record once it has actually
        // been sent. On Artio backpressure (or a disconnect racing the
        // connected flag) trySend returns a negative position and we
        // retain the record to retry — the store-and-replay behaviour
        // the drop-copy reconnect test relies on.
        DropCopyTradeRecord record = dc.queue().peek();
        if (record == null) {
            return false;
        }
        final TradeCaptureReportEncoder encoder;
        try {
            encoder = builder.build(record, dc.firmId());
        } catch (final RuntimeException e) {
            // Unbuildable record: drop it so it cannot wedge the queue.
            dc.queue().poll();
            LOG.warn("Dropping unbuildable TradeCaptureReport firmId={}", dc.firmId(), e);
            return true;
        }
        final long pos;
        try {
            // T-0135: serialise concurrent `trySend` against the same
            // Session — the drop-copy thread races against the
            // FixLibrary poll thread and the matching-event poller.
            // T-0152: all sends serialize through SessionOutboundWriter.
            pos = SessionOutboundWriter.send(dcSession, encoder);
        } catch (final RuntimeException e) {
            LOG.warn("Error sending TradeCaptureReport firmId={} — will retry",
                    dc.firmId(), e);
            return false;
        }
        if (pos >= 0L) {
            dc.queue().poll();
            return true;
        }
        LOG.warn("Artio backpressure on TradeCaptureReport rc={} firmId={} — will retry",
                pos, dc.firmId());
        return false;
    }

    /// Signals the consumer thread to stop at the next idle opportunity.
    public void stop() {
        running = false;
    }
}
