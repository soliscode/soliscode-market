/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.failover;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.Client;
import io.etcd.jetcd.Watch;
import io.etcd.jetcd.watch.WatchEvent;

/// Production jetcd-backed implementation of [LeaseObserver].
///
/// One `Watch.Watcher` per lease key. The watcher streams change events;
/// when an event with `EventType.DELETE` arrives, the configured
/// callback fires.
///
/// jetcd's Watch API is reactive — there is no polling. Events arrive on
/// jetcd's internal watch-executor threads. The orchestrator's callback
/// must be quick (it shouldn't block); for the [FailoverPolicy], the
/// callback enqueues a handoff onto the coordinator's executor and
/// returns immediately.
///
/// On `close()` all watchers are closed and the resulting events stop.
public final class EtcdLeaseObserver implements LeaseObserver {

    private static final Logger LOG = LoggerFactory.getLogger(EtcdLeaseObserver.class);

    private final Client client;
    private final FailoverRegistry registry;
    private final Map<Integer, Watch.Watcher> watchers = new ConcurrentHashMap<>();

    /// Creates an observer that watches shard leases and updates the registry.
    ///
    /// @param clientArg the jetcd client
    /// @param registryArg the registry updated as shard primaries change
    public EtcdLeaseObserver(final Client clientArg, final FailoverRegistry registryArg) {
        this.client = clientArg;
        this.registry = registryArg;
    }

    @Override
    public void subscribe(final int shardId, final Consumer<Integer> onLeaseLost) {
        ShardFailoverConfig cfg = registry.get(shardId)
            .orElseThrow(() -> new IllegalArgumentException(
                "No failover config for shard " + shardId));
        ByteSequence key = ByteSequence.from(cfg.leaseKey(), StandardCharsets.UTF_8);
        Watch.Watcher watcher = client.getWatchClient().watch(key, response -> {
            for (final WatchEvent ev : response.getEvents()) {
                if (ev.getEventType() == WatchEvent.EventType.DELETE) {
                    LOG.info("Lease key {} deleted (shard {}); triggering failover",
                        cfg.leaseKey(), shardId);
                    try {
                        onLeaseLost.accept(shardId);
                    } catch (final RuntimeException e) {
                        LOG.warn("onLeaseLost callback threw: {}", e.getMessage(), e);
                    }
                }
            }
        });
        watchers.put(shardId, watcher);
    }

    @Override
    public void close() {
        for (final Watch.Watcher w : watchers.values()) {
            try {
                w.close();
            } catch (final RuntimeException e) {
                LOG.warn("Error closing watcher: {}", e.getMessage());
            }
        }
        watchers.clear();
    }
}
