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
    PLANNED,
    STOPPED,
    UPGRADED,
    STARTED,
    READY,
    VERIFIED,
    ADVANCED,

    STARTUP_FAILED,
    ABORTED,
    ROLLED_BACK
}
