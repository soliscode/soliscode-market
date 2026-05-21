package com.soliscode.market.orchestrator.deploy;

import org.jspecify.annotations.Nullable;

/// One process's deploy state during a rolling deploy.
///
/// Persisted in etcd at
/// `/market/orchestrator/deploys/<deployId>/state/<processId>` by
/// [com.soliscode.market.orchestrator.etcd.EtcdDeployStateStore]. The
/// coordinator advances the state machine via CAS on modRevision.
///
/// @param deployId stable id for the deploy this step belongs to
/// @param processId fully-qualified id of the supervised process
///   (`<hostId>:<role>`, e.g. `host-2:matching-standby`)
/// @param state current state per the per-process state machine
/// @param attemptNumber 1-based attempt counter; increments on retry
///   after `STARTUP_FAILED`
/// @param startedAtNs `System.nanoTime()` at which this step entered its
///   first non-`PLANNED` state; 0 until then
/// @param lastTransitionAtNs `System.nanoTime()` at the most recent
///   state transition; for verify-timeout calculation
/// @param errorMessage failure description when `state == STARTUP_FAILED`
///   or `ABORTED`; null otherwise
public record DeployStepRecord(
    String deployId,
    String processId,
    DeployState state,
    int attemptNumber,
    long startedAtNs,
    long lastTransitionAtNs,
    @Nullable String errorMessage
) {
    public DeployStepRecord {
        if (deployId == null || deployId.isBlank()) {
            throw new IllegalArgumentException("deployId required");
        }
        if (processId == null || processId.isBlank()) {
            throw new IllegalArgumentException("processId required");
        }
        if (state == null) {
            throw new IllegalArgumentException("state required");
        }
        if (attemptNumber < 1) {
            throw new IllegalArgumentException("attemptNumber must be >= 1");
        }
    }

    /// Initial step in the `PLANNED` state.
    public static DeployStepRecord initial(final String deployId, final String processId) {
        long now = System.nanoTime();
        return new DeployStepRecord(deployId, processId, DeployState.PLANNED, 1, 0, now, null);
    }

    public DeployStepRecord withState(final DeployState newState) {
        long now = System.nanoTime();
        long started = state == DeployState.PLANNED && newState != DeployState.PLANNED
            ? now : startedAtNs;
        return new DeployStepRecord(deployId, processId, newState, attemptNumber,
            started, now, errorMessage);
    }

    public DeployStepRecord withError(final DeployState newState, final String error) {
        long now = System.nanoTime();
        return new DeployStepRecord(deployId, processId, newState, attemptNumber,
            startedAtNs, now, error);
    }

    public DeployStepRecord nextAttempt() {
        return new DeployStepRecord(deployId, processId, DeployState.PLANNED,
            attemptNumber + 1, 0, System.nanoTime(), null);
    }
}
