/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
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
    ///
    /// @param deployId the deploy the step belongs to
    /// @param processId the process the step is for
    /// @return the step record with its revision, or empty if not present
    Optional<StepWithRevision> read(String deployId, String processId);

    /// Reads every step record belonging to a deploy.
    ///
    /// @param deployId the deploy to read
    /// @return all step records for the deploy, possibly empty
    List<DeployStepRecord> readAll(String deployId);

    /// Lists every deploy id currently present in the store. Used by
    /// [DeployDriver#resumeInFlightDeploys] on coordinator startup
    /// (Rule CRD-4).
    ///
    /// @return every deploy id currently present in the store
    List<String> listDeployIds();

    /// CAS-write a step record. `expectedModRevision == 0` creates the
    /// record; otherwise updates only if the current revision matches.
    /// Returns the new revision on success, empty if CAS failed.
    ///
    /// @param next the step record to write
    /// @param expectedModRevision the expected current revision, or 0 to create
    /// @return the new revision on success, or empty if the CAS failed
    Optional<Long> compareAndWrite(DeployStepRecord next, long expectedModRevision);

    /// Test-only: removes every key for a deploy.
    ///
    /// @param deployId the deploy whose keys to remove
    void deleteForTest(String deployId);

    /// A step record paired with its underlying-store revision.
    ///
    /// @param record the deploy step record that was read
    /// @param modRevision the store revision the record was read at
    record StepWithRevision(DeployStepRecord record, long modRevision) {
        /// Unwraps an optional step-with-revision to a nullable reference.
        ///
        /// @param opt the optional to unwrap
        /// @return the contained value, or null if the optional is empty
        public static @Nullable StepWithRevision orNull(final Optional<StepWithRevision> opt) {
            return opt.orElse(null);
        }
    }
}
