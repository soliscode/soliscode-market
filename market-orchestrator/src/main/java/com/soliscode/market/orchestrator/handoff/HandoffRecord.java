/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.handoff;

import org.jspecify.annotations.Nullable;

/// Coordinator's authoritative record of a handoff in flight. Written to
/// etcd under a well-known key; primary and standby read it to determine
/// their role and obligations.
///
/// All fields are immutable; the coordinator advances the protocol by
/// writing a new `HandoffRecord` with an incremented [#epoch] and the next
/// [#state]. The fencing token [#fenceSeqNum] is set when the coordinator
/// enters [HandoffState#DRAINING] and never decreases.
///
/// @param epoch monotonically increasing handoff epoch — incremented on every
///   coordinator state transition. Workers use this to detect stale state
///   without polling forever.
/// @param state current coordinator phase
/// @param primaryId identity of the worker currently holding (or relinquishing)
///   primary role
/// @param standbyId identity of the worker promoting to primary
/// @param fenceSeqNum the fence value F; primary may accept up to and
///   including F, standby promotes at F+1. Zero until [HandoffState#DRAINING].
/// @param leaseHolder current lease holder identity per etcd. Empty when the
///   lease has been released and not yet re-acquired.
public record HandoffRecord(
    long epoch,
    HandoffState state,
    String primaryId,
    String standbyId,
    long fenceSeqNum,
    @Nullable String leaseHolder
) {
    /// Initial steady state with the given primary and standby identities.
    ///
    /// @param primaryId the initial primary's identity
    /// @param standbyId the initial standby's identity
    /// @return a steady-state handoff record at epoch 0
    public static HandoffRecord initial(final String primaryId, final String standbyId) {
        return new HandoffRecord(0, HandoffState.STEADY, primaryId, standbyId, 0, primaryId);
    }
}
