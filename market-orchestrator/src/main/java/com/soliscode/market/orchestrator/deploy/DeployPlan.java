/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.deploy;

import java.util.List;

/// The ordered list of per-process advance steps a [DeployDriver]
/// will work through for one rolling deploy.
///
/// Per Rule ROLL-1, the smallest unit advanced is one OS process. The
/// plan's order matters — it encodes the dependency ordering implied by
/// the deploy topology (e.g. matching standby before matching primary
/// before session, etc.). The driver advances one process from
/// `PLANNED` to `ADVANCED` before starting the next.
///
/// @param deployId stable id (typically `epochMillis-uuid`)
/// @param processIds ordered list of fully-qualified process ids
///   (`<hostId>:<role>`)
/// @param manifestVersion the manifest version this plan was computed
///   against
public record DeployPlan(
    String deployId,
    List<String> processIds,
    int manifestVersion
) {
    /// Validates the plan's required fields and defensively copies the process ids.
    public DeployPlan {
        if (deployId == null || deployId.isBlank()) {
            throw new IllegalArgumentException("deployId required");
        }
        if (processIds == null || processIds.isEmpty()) {
            throw new IllegalArgumentException("processIds must be non-empty");
        }
        if (manifestVersion <= 0) {
            throw new IllegalArgumentException("manifestVersion must be positive");
        }
        processIds = List.copyOf(processIds);
    }
}
