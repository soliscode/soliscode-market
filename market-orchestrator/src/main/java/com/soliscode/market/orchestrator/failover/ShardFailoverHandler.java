/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.failover;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.orchestrator.audit.AuditMirror;
import com.soliscode.market.orchestrator.audit.AuditRecord;
import com.soliscode.market.orchestrator.handoff.SeqNumFencedHandoff;
import com.soliscode.market.orchestrator.handoff.WorkerReportStore;

/// Per-shard failover handler.
///
/// One instance per matching shard the orchestrator supervises. On
/// invocation by [FailoverPolicy], runs the T-0081 sequence-number-fenced
/// handoff protocol via the injected [SeqNumFencedHandoff] (which owns
/// the per-shard `HandoffStore`), updates [FailoverRegistry] with the
/// swapped primary/standby identities, and emits FAILOVER_INITIATED /
/// FAILOVER_COMPLETED audit records.
///
/// Stateless and thread-safe — [#handle(int)] holds no locks beyond the
/// handoff protocol's own CAS-on-etcd-modRevision.
public final class ShardFailoverHandler {

    private static final Logger LOG = LoggerFactory.getLogger(ShardFailoverHandler.class);

    private final FailoverRegistry registry;
    private final java.util.function.IntFunction<SeqNumFencedHandoff> handoffForShard;
    private final WorkerReportStore reportStore;
    private final AuditMirror auditMirror;
    private final Duration phaseTimeout;

    /// Creates a handler that runs a fenced handoff for a failed shard.
    ///
    /// @param registryArg the failover registry holding per-shard configs
    /// @param handoffForShardArg factory producing a handoff driver per shard
    /// @param reportStoreArg the worker-report store the handoff polls
    /// @param auditMirrorArg the audit mirror that records failover events
    /// @param phaseTimeoutArg the maximum time to wait for any handoff phase
    public ShardFailoverHandler(final FailoverRegistry registryArg,
                                  final java.util.function.IntFunction<SeqNumFencedHandoff> handoffForShardArg,
                                  final WorkerReportStore reportStoreArg,
                                  final AuditMirror auditMirrorArg,
                                  final Duration phaseTimeoutArg) {
        this.registry = registryArg;
        this.handoffForShard = handoffForShardArg;
        this.reportStore = reportStoreArg;
        this.auditMirror = auditMirrorArg;
        this.phaseTimeout = phaseTimeoutArg;
    }

    /// Runs the handoff for one shard. Returns the new primary id.
    ///
    /// @param shardId the shard to fail over
    /// @return the identity of the new primary after the handoff
    public String handle(final int shardId) {
        ShardFailoverConfig cfg = registry.get(shardId)
            .orElseThrow(() -> new IllegalArgumentException(
                "No failover config for shard " + shardId));
        SeqNumFencedHandoff handoff = handoffForShard.apply(shardId);

        emitInitiated(shardId, cfg);

        // The handoff protocol assumes a STEADY record exists from a
        // prior initialization. If not (first-time failover), seed it.
        handoff.initialize(cfg.primaryId(), cfg.standbyId());

        String newPrimaryId;
        try {
            newPrimaryId = handoff.runOneHandoff(reportStore, phaseTimeout);
        } catch (final RuntimeException e) {
            emitFailed(shardId, cfg, e.getMessage());
            throw e;
        }

        registry.recordHandoffComplete(shardId, newPrimaryId);
        emitCompleted(shardId, cfg, newPrimaryId);
        LOG.info("Failover complete for shard {} — new primary {}", shardId, newPrimaryId);
        return newPrimaryId;
    }

    private void emitInitiated(final int shardId, final ShardFailoverConfig cfg) {
        auditMirror.append(new AuditRecord(
            recordId(),
            AuditRecord.EventType.FAILOVER_INITIATED,
            "policy:failover",
            Map.of(
                "shardId", Integer.toString(shardId),
                "oldPrimary", cfg.primaryId(),
                "candidateStandby", cfg.standbyId(),
                "leaseKey", cfg.leaseKey()),
            "failover initiated for shard " + shardId,
            AuditRecord.Outcome.OK,
            null,
            System.currentTimeMillis()));
    }

    private void emitCompleted(final int shardId, final ShardFailoverConfig cfg, final String newPrimary) {
        auditMirror.append(new AuditRecord(
            recordId(),
            AuditRecord.EventType.FAILOVER_COMPLETED,
            "policy:failover",
            Map.of(
                "shardId", Integer.toString(shardId),
                "oldPrimary", cfg.primaryId(),
                "newPrimary", newPrimary),
            "failover completed for shard " + shardId,
            AuditRecord.Outcome.OK,
            null,
            System.currentTimeMillis()));
    }

    private void emitFailed(final int shardId, final ShardFailoverConfig cfg, final @Nullable String error) {
        auditMirror.append(new AuditRecord(
            recordId(),
            AuditRecord.EventType.FAILOVER_INITIATED,
            "policy:failover",
            Map.of(
                "shardId", Integer.toString(shardId),
                "oldPrimary", cfg.primaryId(),
                "candidateStandby", cfg.standbyId()),
            "failover protocol aborted for shard " + shardId,
            AuditRecord.Outcome.FAILED,
            error,
            System.currentTimeMillis()));
    }

    private static String recordId() {
        return System.currentTimeMillis() + "-" + UUID.randomUUID().toString().substring(0, 8);
    }
}
