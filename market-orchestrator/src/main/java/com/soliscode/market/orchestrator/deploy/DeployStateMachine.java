/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.deploy;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

import org.jspecify.annotations.Nullable;

/// Per-process deploy state machine — pure transition logic.
///
/// Encodes the legal transitions from F-036 design.md §3.2:
///
///   PLANNED ─stop→ STOPPED ─upgrade→ UPGRADED ─start→ STARTED ─health-ok→ READY
///                                                                          │
///                                                                  role-readiness
///                                                                          │
///                                                                          ▼
///                                                                      VERIFIED
///                                                                          │
///                                                                          ▼
///                                                                      ADVANCED
///
/// Failure paths:
///
///   - STARTED → STARTUP_FAILED (timeout)
///   - any → ABORTED (operator)
///   - STARTUP_FAILED → ROLLED_BACK (post-rollback)
///
/// Used by [DeployDriver] to validate each transition before persisting
/// to [com.soliscode.market.orchestrator.etcd.EtcdDeployStateStore].
///
/// Stateless and thread-safe — all methods are pure functions of the
/// arguments.
public final class DeployStateMachine {

    private static final Map<DeployState, Set<DeployState>> ALLOWED =
        new EnumMap<>(DeployState.class);

    static {
        ALLOWED.put(DeployState.PLANNED, EnumSet.of(
            DeployState.STOPPED, DeployState.ABORTED));
        ALLOWED.put(DeployState.STOPPED, EnumSet.of(
            DeployState.UPGRADED, DeployState.ABORTED));
        ALLOWED.put(DeployState.UPGRADED, EnumSet.of(
            DeployState.STARTED, DeployState.ABORTED));
        ALLOWED.put(DeployState.STARTED, EnumSet.of(
            DeployState.READY, DeployState.STARTUP_FAILED, DeployState.ABORTED));
        ALLOWED.put(DeployState.READY, EnumSet.of(
            DeployState.VERIFIED, DeployState.ABORTED));
        ALLOWED.put(DeployState.VERIFIED, EnumSet.of(
            DeployState.ADVANCED, DeployState.ABORTED));
        // Terminal states: ADVANCED, ABORTED, ROLLED_BACK
        ALLOWED.put(DeployState.ADVANCED, EnumSet.noneOf(DeployState.class));
        ALLOWED.put(DeployState.ABORTED, EnumSet.noneOf(DeployState.class));
        ALLOWED.put(DeployState.ROLLED_BACK, EnumSet.noneOf(DeployState.class));
        ALLOWED.put(DeployState.STARTUP_FAILED, EnumSet.of(
            DeployState.PLANNED,        // retry (next attempt)
            DeployState.ROLLED_BACK,
            DeployState.ABORTED));
    }

    /// Creates a stateless deploy state machine.
    public DeployStateMachine() {
    }

    /// Returns whether a transition between two states is legal.
    ///
    /// @param from the current state
    /// @param to the proposed next state
    /// @return `true` if the transition from `from` to `to` is allowed
    public boolean isValidTransition(final DeployState from, final DeployState to) {
        Set<DeployState> next = ALLOWED.get(from);
        return next != null && next.contains(to);
    }

    /// Returns true iff the state is a terminal of the per-process state
    /// machine: ADVANCED (success), ABORTED, or ROLLED_BACK.
    ///
    /// @param state the state to test
    /// @return `true` if the state is terminal
    public boolean isTerminal(final DeployState state) {
        return state == DeployState.ADVANCED
            || state == DeployState.ABORTED
            || state == DeployState.ROLLED_BACK;
    }

    /// Returns the action the coordinator must take at the current state to
    /// drive the next transition. STOPPED/UPGRADED/STARTED → an agent call;
    /// READY → a role-specific readiness check; VERIFIED → an advance write.
    ///
    /// @param current the current deploy state
    /// @return the action to take, or `NONE` for terminal states
    public StepAction actionFor(final DeployState current) {
        return switch (current) {
            case PLANNED -> StepAction.STOP_OLD_PROCESS;
            case STOPPED -> StepAction.UPGRADE_ARTIFACT;
            case UPGRADED -> StepAction.START_NEW_PROCESS;
            case STARTED -> StepAction.AWAIT_HEALTH_UP;
            case READY -> StepAction.AWAIT_ROLE_READY;
            case VERIFIED -> StepAction.WRITE_ADVANCED;
            case ADVANCED, ABORTED, ROLLED_BACK, STARTUP_FAILED -> StepAction.NONE;
        };
    }

    /// The natural successor of `current` along the happy path. Returns
    /// null for terminal states.
    ///
    /// @param current the current deploy state
    /// @return the happy-path successor state, or null if `current` is terminal
    public @Nullable DeployState successorOnSuccess(final DeployState current) {
        return switch (current) {
            case PLANNED -> DeployState.STOPPED;
            case STOPPED -> DeployState.UPGRADED;
            case UPGRADED -> DeployState.STARTED;
            case STARTED -> DeployState.READY;
            case READY -> DeployState.VERIFIED;
            case VERIFIED -> DeployState.ADVANCED;
            case ADVANCED, ABORTED, ROLLED_BACK, STARTUP_FAILED -> null;
        };
    }

    /// Action the [DeployDriver] should take at the current state. Names
    /// are imperative rather than declarative — they answer "what does
    /// the coordinator do next?"
    public enum StepAction {
        /// Tell the agent to stop the old process (SIGTERM-with-grace
        /// per Rule AGT-3).
        STOP_OLD_PROCESS,
        /// Stage the new artifact on the host (file copy / symlink swap).
        /// v1: assumes pre-staged; this is a no-op transition.
        UPGRADE_ARTIFACT,
        /// Tell the agent to start the role with the new artifact.
        START_NEW_PROCESS,
        /// Poll `/actuator/health` via the agent until UP or until the
        /// verify-timeout fires.
        AWAIT_HEALTH_UP,
        /// Role-specific readiness check (e.g. matching standby's
        /// replication-lag tolerance). v1 default: pass-through.
        AWAIT_ROLE_READY,
        /// Write the ADVANCED state record and move the deploy cursor
        /// to the next process.
        WRITE_ADVANCED,
        /// Terminal — no action.
        NONE
    }
}
