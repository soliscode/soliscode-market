/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.failover;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/// Holds the orchestrator's view of which shards exist and their
/// per-shard failover configuration.
///
/// At startup, the orchestrator loads one [ShardFailoverConfig] per
/// matching shard from the manifest. After a successful handoff, the
/// registry is updated to reflect the swapped `(primaryId, standbyId)`
/// — atomically via an `AtomicReference` of an immutable map, mirroring
/// the volatile-swap routing-map pattern from
/// `docs/tech-design/modules/market-session.md §5.11` (ADR-028 G1).
///
/// Thread safety: all reads are lock-free via `AtomicReference`; writes
/// (post-handoff role swap) are serialised by the coordinator thread.
public final class FailoverRegistry {

    private final AtomicReference<Map<Integer, ShardFailoverConfig>> byShardId;

    /// Creates a registry seeded with one config per matching shard.
    ///
    /// @param initial the per-shard failover configs (shard ids must be unique)
    public FailoverRegistry(final List<ShardFailoverConfig> initial) {
        Map<Integer, ShardFailoverConfig> map = new HashMap<>();
        for (final ShardFailoverConfig c : initial) {
            if (map.put(c.shardId(), c) != null) {
                throw new IllegalArgumentException(
                    "Duplicate shardId in failover config: " + c.shardId());
            }
        }
        this.byShardId = new AtomicReference<>(Map.copyOf(map));
    }

    /// Returns the failover config for a shard, if known.
    ///
    /// @param shardId the shard to look up
    /// @return the shard's failover config, or empty if not registered
    public Optional<ShardFailoverConfig> get(final int shardId) {
        return Optional.ofNullable(snapshot().get(shardId));
    }

    /// Returns every registered shard's failover config.
    ///
    /// @return a snapshot of every registered shard's failover config
    public List<ShardFailoverConfig> all() {
        return List.copyOf(snapshot().values());
    }

    /// Swaps the primary and standby identities for a shard after a
    /// successful handoff. Atomic-snapshot replacement; concurrent
    /// readers see either the pre-swap or post-swap snapshot, never an
    /// inconsistent intermediate.
    ///
    /// @param shardId the shard whose roles to swap
    /// @param newPrimaryId the promoted standby's id, now the primary
    public void recordHandoffComplete(final int shardId, final String newPrimaryId) {
        byShardId.updateAndGet(current -> {
            ShardFailoverConfig prior = current.get(shardId);
            if (prior == null) {
                throw new IllegalArgumentException(
                    "No shard " + shardId + " in registry");
            }
            if (!prior.standbyId().equals(newPrimaryId)) {
                throw new IllegalStateException(
                    "Handoff completed with newPrimaryId=" + newPrimaryId
                    + " but registry standby was " + prior.standbyId());
            }
            ShardFailoverConfig next = new ShardFailoverConfig(
                prior.shardId(),
                prior.leaseKey(),
                prior.handoffKey(),
                newPrimaryId,
                prior.primaryId());
            Map<Integer, ShardFailoverConfig> updated = new HashMap<>(current);
            updated.put(shardId, next);
            return Map.copyOf(updated);
        });
    }

    private Map<Integer, ShardFailoverConfig> snapshot() {
        return Objects.requireNonNull(byShardId.get());
    }
}
