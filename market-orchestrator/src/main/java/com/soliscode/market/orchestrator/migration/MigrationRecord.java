package com.soliscode.market.orchestrator.migration;

import org.jspecify.annotations.Nullable;

/// In-flight instrument-migration record persisted at
/// `/market/orchestrator/migrations/<instrumentId>` per ADR-028.
///
/// @param instrumentId the instrument being migrated
/// @param sourceShardId origin matching shard
/// @param targetShardId destination matching shard
/// @param reason which policy initiated the migration
/// @param phase current phase per the ADR-028 state machine
/// @param fenceSeqNum cut-over fence value; 0 until SYNC completes
/// @param operatorOrPolicy identity of the initiator — operator name when
///   reason is `OPERATOR`, otherwise the policy-component identifier
/// @param startedAtEpochMillis when the migration began
/// @param updatedAtEpochMillis when the record was last updated
/// @param errorMessage non-null only when the migration has aborted
public record MigrationRecord(
    int instrumentId,
    int sourceShardId,
    int targetShardId,
    MigrationReason reason,
    Phase phase,
    long fenceSeqNum,
    String operatorOrPolicy,
    long startedAtEpochMillis,
    long updatedAtEpochMillis,
    @Nullable String errorMessage
) {
    public MigrationRecord {
        if (instrumentId <= 0) {
            throw new IllegalArgumentException("instrumentId must be positive");
        }
        if (reason == null) {
            throw new IllegalArgumentException("reason required");
        }
        if (phase == null) {
            throw new IllegalArgumentException("phase required");
        }
        if (operatorOrPolicy == null || operatorOrPolicy.isBlank()) {
            throw new IllegalArgumentException("operatorOrPolicy required");
        }
    }

    /// Per ADR-028's five-phase live-migration protocol.
    public enum Phase {
        SUBSCRIBE,
        INITIAL_SNAPSHOT,
        CATCH_UP,
        SYNC,
        CUT_OVER,
        DONE,
        ABORTED
    }

    /// Why a migration was triggered. Used in the audit record and for
    /// per-reason metric labelling.
    public enum MigrationReason {
        FAILOVER,
        LOAD_BALANCING,
        ACTIVATION,
        EVICTION,
        OPERATOR
    }
}
