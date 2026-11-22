/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.failover;

/// Per-shard failover configuration used by [FailoverPolicy].
///
/// Bound at orchestrator startup from the manifest + per-shard config.
/// Identifies the etcd lease key the policy watches, the handoff record
/// key the protocol uses for this shard, and the worker identities the
/// handoff coordinator drives.
///
/// @param shardId the venue's shard identifier (typically the matching
///   shard index; 0 if non-sharded)
/// @param leaseKey etcd path the matching primary holds the lease on
///   (e.g. `/market/matching/lease/<shardId>` — per Feature 012)
/// @param handoffKey etcd path where this shard's [com.soliscode.market.orchestrator.handoff.HandoffRecord]
///   lives (e.g. `/market/orchestrator/handoff/<shardId>`)
/// @param primaryId identity of the worker currently expected to be
///   primary (matches the worker's self-id in the worker report store)
/// @param standbyId identity of the worker currently expected to be
///   standby — promotes on failover
public record ShardFailoverConfig(
    int shardId,
    String leaseKey,
    String handoffKey,
    String primaryId,
    String standbyId
) {
    /// Validates the shard id, lease key, and handoff key.
    public ShardFailoverConfig {
        if (shardId < 0) {
            throw new IllegalArgumentException("shardId must be non-negative");
        }
        if (leaseKey == null || leaseKey.isBlank()) {
            throw new IllegalArgumentException("leaseKey required");
        }
        if (handoffKey == null || handoffKey.isBlank()) {
            throw new IllegalArgumentException("handoffKey required");
        }
        if (primaryId == null || primaryId.isBlank()) {
            throw new IllegalArgumentException("primaryId required");
        }
        if (standbyId == null || standbyId.isBlank()) {
            throw new IllegalArgumentException("standbyId required");
        }
        if (primaryId.equals(standbyId)) {
            throw new IllegalArgumentException(
                "primaryId and standbyId must differ (got " + primaryId + ")");
        }
    }
}
