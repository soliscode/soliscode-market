/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.deploy;

import java.util.List;

import org.jspecify.annotations.Nullable;

/// Snapshot of a deploy's current state. Returned from
/// [DeployHandle#status()] and the coordinator's `/status` REST endpoint.
///
/// @param deployId stable id
/// @param overall summary state of the deploy (see [Overall])
/// @param currentProcessId process the driver is actively working on,
///   or null when the deploy is complete or aborted
/// @param steps per-process step records (one per processId in the plan)
/// @param blockedReason if `overall == BLOCKED`, the precondition that
///   prevented advance — surfaced as the operator-actionable error
/// @param errorMessage non-null when `overall == FAILED` or `ABORTED`
public record DeployStatus(
    String deployId,
    Overall overall,
    @Nullable String currentProcessId,
    List<DeployStepRecord> steps,
    @Nullable String blockedReason,
    @Nullable String errorMessage
) {
    /// Validates required fields and defensively copies the step list.
    public DeployStatus {
        if (deployId == null || deployId.isBlank()) {
            throw new IllegalArgumentException("deployId required");
        }
        if (overall == null) {
            throw new IllegalArgumentException("overall required");
        }
        steps = List.copyOf(steps);
    }

    /// Summary state of a deploy.
    public enum Overall {
        /// Initial state — no step has advanced yet.
        PLANNED,
        /// At least one step is past PLANNED.
        IN_PROGRESS,
        /// A precondition prevents the next advance (Rule ROLL-2).
        BLOCKED,
        /// All steps reached ADVANCED.
        COMPLETED,
        /// A step entered STARTUP_FAILED beyond retries.
        FAILED,
        /// Operator aborted (or precondition-induced abort).
        ABORTED
    }
}
