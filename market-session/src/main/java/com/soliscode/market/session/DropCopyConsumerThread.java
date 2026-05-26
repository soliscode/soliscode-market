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
            boolean anyPolled = false;
            for (DropCopySessionState dc : dispatcher.allSessions()) {
                DropCopyTradeRecord record = dc.queue().poll();
                if (record != null) {
                    try {
                        TradeCaptureReportEncoder encoder = builder.build(record);
                        long pos = dc.session().trySend(encoder);
                        if (pos < 0L) {
                            LOG.warn("Artio backpressure on TradeCaptureReport rc={} session={}",
                                    pos, dc.session().compositeKey());
                        }
                    } catch (RuntimeException e) {
                        LOG.warn("Error sending TradeCaptureReport to session={}",
                                dc.session().compositeKey(), e);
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
