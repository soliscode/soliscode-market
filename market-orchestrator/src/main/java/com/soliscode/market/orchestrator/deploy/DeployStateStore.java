package com.soliscode.market.orchestrator.deploy;

import java.util.List;
import java.util.Optional;

import org.jspecify.annotations.Nullable;

/// Abstract CAS-able store for per-process deploy step records.
///
/// Two implementations:
///
///   - `EtcdDeployStateStore` — production, jetcd-backed at
///     `/market/orchestrator/deploys/<deployId>/state/<processId>`.
///   - In-memory test substitute (in `src/test`) for unit-testing
///     [DeployDriver] without etcd.
///
/// Mirrors the [com.soliscode.market.orchestrator.handoff.HandoffStore]
/// pattern from the T-0081 spike.
public interface DeployStateStore {

    /// Reads one step record by `deployId` + `processId`.
    Optional<StepWithRevision> read(String deployId, String processId);

    /// Reads every step record belonging to a deploy.
    List<DeployStepRecord> readAll(String deployId);

    /// Lists every deploy id currently present in the store. Used by
    /// [DeployDriver#resumeInFlightDeploys] on coordinator startup
    /// (Rule CRD-4).
    List<String> listDeployIds();

    /// CAS-write a step record. `expectedModRevision == 0` creates the
    /// record; otherwise updates only if the current revision matches.
    /// Returns the new revision on success, empty if CAS failed.
    Optional<Long> compareAndWrite(DeployStepRecord next, long expectedModRevision);

    /// Test-only: removes every key for a deploy.
    void deleteForTest(String deployId);

    /// A step record paired with its underlying-store revision.
    record StepWithRevision(DeployStepRecord record, long modRevision) {
        public static @Nullable StepWithRevision orNull(final Optional<StepWithRevision> opt) {
            return opt.orElse(null);
        }
    }
}
