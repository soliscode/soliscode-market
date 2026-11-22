/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.deploy;

/// Per-process state during a rolling deploy, per F-036 design.md §3.2.
///
/// ```
/// PLANNED ── stop ──▶ STOPPED ── upgrade ──▶ UPGRADED ── start ──▶ STARTED
///                                                                     │
///                                                              health-ok │
///                                                                     ▼
///                                                                  READY
///                                                                     │
///                                                          role-readiness │
///                                                                     ▼
///                                                                 VERIFIED
///                                                                     │
///                                                       coordinator advances │
///                                                                     ▼
///                                                                 ADVANCED
/// ```
///
/// Failure paths:
///
///   - `STARTED → STARTUP_FAILED` if verify-timeout elapses without `READY`
///   - Any state → `ABORTED` on operator-initiated abort
///   - `ROLLED_BACK` after a successful rollback
public enum DeployState {
    /// Step is planned but not yet started.
    PLANNED,
    /// The old process has been stopped.
    STOPPED,
    /// The artifact has been upgraded on the host.
    UPGRADED,
    /// The new process has been started.
    STARTED,
    /// The process passed its health check.
    READY,
    /// The process passed its role-readiness check.
    VERIFIED,
    /// The coordinator has advanced past this step.
    ADVANCED,

    /// The process failed to come up before the verify timeout.
    STARTUP_FAILED,
    /// The step was aborted by the operator.
    ABORTED,
    /// The step was rolled back after a failure.
    ROLLED_BACK
}
