/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd;

import java.util.Objects;
import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.marketdata.MarketDataLeaseHolder;

/// T-0121 — Artio-backed market-data acceptor.
///
/// Replaces the QFJ-based `MarketDataFIXAcceptor` when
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
/// **Threading (T-0143 / ADR-033)** — in primary roles the
/// [com.soliscode.market.marketdata.MdEventPump] owns both the broker fan-out and the initial-snapshot
/// drain on one thread; wiring calls [#setExternalSnapshotDrain] before
/// [#start()] so this acceptor skips its own drain thread and forwards
/// the bridge's wake callback to the pump. In relay/standby processes
/// (no pump) the acceptor spawns the legacy `md-snapshot-delivery`
/// thread with its `parkNanos(1s)` heartbeat + wake-on-pending loop.
public class MarketDataArtioAcceptor {

    private static final Logger LOG = LoggerFactory.getLogger(MarketDataArtioAcceptor.class);

    private final MdArtioFixWriterPool writerPool;
    private final MdFixAcceptorBridge bridge;
    private final MarketDataLeaseHolder leaseHolder;

    private volatile @Nullable Thread snapshotThread;
    private volatile boolean running = true;

    /// When non-null, an external single-threaded driver (the MD event
    /// pump) owns the snapshot drain; [#start()] skips the local drain
    /// thread and routes the bridge wakeup here instead.
    private volatile @Nullable Runnable externalDrainWake;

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

    /// Hands the snapshot drain to an external single-threaded driver
    /// (T-0143: the MD event pump). Must be called before [#start()].
    /// The pump runs `drainPendingInitialSnapshots` in its loop; the
    /// bridge's pending-snapshot wakeup is routed to the given wake
    /// callback so subscribes are served at thread-wakeup latency.
    ///
    /// @param wake unparks the external driver thread
    public void setExternalSnapshotDrain(final Runnable wake) {
        this.externalDrainWake = Objects.requireNonNull(wake, "wake");
    }

    /// Starts the writer pool and wires the wake-on-pending callback.
    /// Spawns the local snapshot-delivery thread unless an external
    /// drain driver was registered via [#setExternalSnapshotDrain].
    /// Idempotent.
    public void start() {
        if (snapshotThread != null) {
            return;
        }
        writerPool.start();
        running = true;

        final Runnable externalWake = this.externalDrainWake;
        if (externalWake != null) {
            bridge.setPendingSnapshotWakeup(externalWake);
            LOG.info("MarketDataArtioAcceptor started (snapshot drain owned by MD event pump)");
            return;
        }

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
                    // T-0169: stream any queued REPLAY-recovery ranges.
                    bridge.drainPendingReplayRequests();
                    // T-0140: converge full-refresh subscribers lagging the
                    // committed book (self-heals a dropped fan-out). On the
                    // relay shape fan-out and drain are on different threads, so
                    // the convergence pass here is the durable recovery path.
                    bridge.convergeSnapshots();
                }
                LockSupport.parkNanos(this, 1_000_000_000L);
            } catch (final RuntimeException e) {
                LOG.warn("Error in snapshot delivery loop", e);
            }
        }
    }
}
