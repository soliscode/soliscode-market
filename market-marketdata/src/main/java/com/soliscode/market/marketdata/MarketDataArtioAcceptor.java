package com.soliscode.market.marketdata;

import java.util.Objects;
import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.marketdata.fixmd.MdArtioFixWriterPool;
import com.soliscode.market.marketdata.fixmd.MdFixAcceptorBridge;

/// T-0121 — Artio-backed market-data acceptor.
///
/// Replaces the QFJ-based [MarketDataFIXAcceptor] when
/// `market.artio.market-data.enabled=true`. Reduced in scope from the
/// QFJ acceptor (which managed the `ThreadedSocketAcceptor` lifecycle
/// and parsed inbound 35=V): under Artio the engine + library + the
/// `MdArtioSessionHandler` (in `market-app`) own the wire-level
/// concerns, so this acceptor's sole responsibilities are:
///
///   - drive the [MdArtioFixWriterPool] lifecycle (start / stop);
///   - own the synthetic-initial-snapshot drain thread;
///   - wire the bridge's
///     [MdFixAcceptorBridge#setPendingSnapshotWakeup] callback so each
///     subscribe-driven enqueue unparks the drain thread (parity with
///     the QFJ acceptor's T-0113 wake-on-pending behaviour).
///
/// **Threading** — the drain thread (`md-snapshot-delivery`) runs the
/// same `LockSupport.parkNanos(1_000_000_000L)` heartbeat as the QFJ
/// acceptor; the wake callback shortens the latency to a thread-wakeup
/// round-trip. The matching-dispatch thread invokes the bridge's
/// `onBook*` callbacks directly via the broker — this acceptor does
/// not pump that path.
public class MarketDataArtioAcceptor {

    private static final Logger LOG = LoggerFactory.getLogger(MarketDataArtioAcceptor.class);

    private final MdArtioFixWriterPool writerPool;
    private final MdFixAcceptorBridge bridge;
    private final MarketDataLeaseHolder leaseHolder;

    private volatile @Nullable Thread snapshotThread;
    private volatile boolean running = true;

    /// Creates the acceptor. The writer pool is started in [#start()];
    /// the bridge is shared with the matching-dispatch path so no state
    /// transfer is needed here.
    ///
    /// @param writerPoolArg the Artio writer pool (started by this
    ///                      acceptor's [#start()])
    /// @param bridgeArg     the F-038 acceptor bridge
    /// @param leaseHolderArg  lease holder gating snapshot delivery in
    ///                      Topology B/C
    public MarketDataArtioAcceptor(
            final MdArtioFixWriterPool writerPoolArg,
            final MdFixAcceptorBridge bridgeArg,
            final MarketDataLeaseHolder leaseHolderArg) {
        this.writerPool = Objects.requireNonNull(writerPoolArg, "writerPool");
        this.bridge = Objects.requireNonNull(bridgeArg, "bridge");
        this.leaseHolder = Objects.requireNonNull(leaseHolderArg, "leaseHolder");
    }

    /// Starts the writer pool, the snapshot-delivery thread, and wires
    /// the wake-on-pending callback. Idempotent.
    public void start() {
        if (snapshotThread != null) {
            return;
        }
        writerPool.start();
        running = true;

        final Thread thread = new Thread(this::snapshotDeliveryLoop, "md-snapshot-delivery");
        thread.setDaemon(true);
        thread.start();
        snapshotThread = thread;

        bridge.setPendingSnapshotWakeup(() -> LockSupport.unpark(thread));
        LOG.info("MarketDataArtioAcceptor started");
    }

    /// Stops the snapshot-delivery thread and the writer pool.
    /// Idempotent. The Artio engine + library lifecycles are managed
    /// by `MdArtioLibraryConfiguration`, not by this acceptor.
    public void stop() {
        running = false;
        final Thread t = snapshotThread;
        if (t != null) {
            t.interrupt();
            snapshotThread = null;
        }
        writerPool.stop();
        LOG.info("MarketDataArtioAcceptor stopped");
    }

    /// Test reset: cancels any pending initial snapshots queued in the
    /// bridge.
    public void drainPendingEvents() {
        bridge.drainPendingInitialSnapshots();
    }

    /// Synchronously drains pending initial snapshots queued in the
    /// bridge. For unit tests that do not call [#start()] and therefore
    /// have no snapshot-delivery thread running.
    public void drainPendingInitialSnapshots() {
        bridge.drainPendingInitialSnapshots();
    }

    /// Mirrors [MarketDataFIXAcceptor]'s T-0113 wake-on-pending loop:
    /// `parkNanos(1s)` heartbeat with `LockSupport.unpark` from the
    /// bridge on each subscribe-driven enqueue. Drains only while the
    /// lease is held (Topology B/C standby quiesces).
    private void snapshotDeliveryLoop() {
        while (running) {
            try {
                if (leaseHolder.isHeld()) {
                    bridge.drainPendingInitialSnapshots();
                }
                LockSupport.parkNanos(this, 1_000_000_000L);
            } catch (RuntimeException e) {
                LOG.warn("Error in snapshot delivery loop", e);
            }
        }
    }
}
