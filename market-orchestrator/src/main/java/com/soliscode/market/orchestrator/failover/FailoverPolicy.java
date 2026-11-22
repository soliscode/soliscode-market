/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.failover;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// Policy component that observes matching-shard lease keys and invokes
/// the orchestrator's failover handler when a lease is lost.
///
/// Per ADR-028's execution/policy split:
///
///   - **Policy** (this class): when do we fail over? Answer: lease loss
///     observed via [LeaseObserver].
///   - **Execution** (`ShardFailoverHandler` + T-0081 `SeqNumFencedHandoff`):
///     how do we fail over safely? Answer: the fenced-handoff protocol.
///
/// Two independence guarantees:
///
///   - Lease-loss callbacks are dispatched on jetcd watch threads but
///     the actual handoff runs on this policy's dedicated single-thread
///     executor — keeps watch-thread responsiveness and serialises
///     concurrent failover events for the same shard.
///   - The policy is only active when the orchestrator-coordinator
///     holds the coordinator lease (per Rule ORC-1 — single coordinator
///     authority). Standby coordinators do not start the policy; on
///     promotion, the new active coordinator starts it. Wiring is in
///     the coordinator's Spring config — this class is agnostic.
public final class FailoverPolicy implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(FailoverPolicy.class);

    private final FailoverRegistry registry;
    private final LeaseObserver observer;
    private final ShardFailoverHandler handler;
    private final ExecutorService executor;
    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicInteger failoverInvocations = new AtomicInteger(0);
    private final AtomicInteger failoverSuccesses = new AtomicInteger(0);
    private final AtomicInteger failoverFailures = new AtomicInteger(0);

    /// Creates a failover policy over the shard registry, lease observer, and handler.
    ///
    /// @param registryArg the registry of shards to watch
    /// @param observerArg the lease observer that signals lease loss
    /// @param handlerArg the handler that performs a shard failover
    public FailoverPolicy(final FailoverRegistry registryArg,
                            final LeaseObserver observerArg,
                            final ShardFailoverHandler handlerArg) {
        this.registry = registryArg;
        this.observer = observerArg;
        this.handler = handlerArg;
        this.executor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "failover-policy");
            t.setDaemon(true);
            return t;
        });
    }

    /// Begins watching every configured shard. Idempotent.
    public void start() {
        if (!started.compareAndSet(false, true)) {
            return;
        }
        for (final ShardFailoverConfig cfg : registry.all()) {
            observer.subscribe(cfg.shardId(), this::onLeaseLost);
        }
        LOG.info("FailoverPolicy started — watching {} shards", registry.all().size());
    }

    /// Total number of lease-loss events observed since start.
    ///
    /// @return the number of failover invocations since start
    public int failoverInvocations() { return failoverInvocations.get(); }

    /// Total number of failovers that completed successfully.
    ///
    /// @return the number of successful failovers since start
    public int failoverSuccesses() { return failoverSuccesses.get(); }

    /// Total number of failovers that failed.
    ///
    /// @return the number of failed failovers since start
    public int failoverFailures() { return failoverFailures.get(); }

    @Override
    public void close() {
        observer.close();
        executor.shutdownNow();
    }

    // The failover task's future is not kept: the task catches and counts its own failures, and
    // close() stops it with executor.shutdownNow().
    @SuppressWarnings("FutureReturnValueIgnored")
    private void onLeaseLost(final int shardId) {
        failoverInvocations.incrementAndGet();
        executor.submit(() -> {
            try {
                handler.handle(shardId);
                failoverSuccesses.incrementAndGet();
            } catch (final RuntimeException e) {
                failoverFailures.incrementAndGet();
                LOG.warn("Failover for shard {} failed: {}", shardId, e.getMessage(), e);
            }
        });
    }
}
