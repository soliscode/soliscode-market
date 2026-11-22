/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.handoff;

/// Coordinator-driven phases of a sequence-number-fenced primary→standby handoff.
///
/// The state machine is owned by the [SeqNumFencedHandoff] orchestrator. Both
/// primary and standby observe state transitions via etcd and react accordingly.
/// The protocol's invariant: no item with seq-num ≤ X can be accepted by any
/// process after the new primary has accepted seq-num X+1.
public enum HandoffState {
    /// Steady state — primary is accepting work; standby is idle (replayed up
    /// to the primary's current seq-num and ready).
    STEADY,

    /// Coordinator has set a fence value `F`. The primary may continue to
    /// accept up to and including seq-num `F`, then must refuse further work
    /// and report `DRAIN_STOPPED`.
    DRAINING,

    /// Primary has reported it stopped at seq-num ≤ F. Coordinator is waiting
    /// for the standby to confirm it has replayed to F before promoting it.
    AWAITING_REPLAY,

    /// Standby has reported it replayed to F and is ready to be promoted.
    /// Coordinator releases the lease and writes the new-primary identity.
    PROMOTING,

    /// New primary has acked promotion at seq-num F+1. Old primary is fenced
    /// (will reject any further submissions). Steady state resumes from the
    /// next item.
    COMPLETE
}
