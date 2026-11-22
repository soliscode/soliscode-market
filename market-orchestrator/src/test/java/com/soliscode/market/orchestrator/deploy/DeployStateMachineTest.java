/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.deploy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Unit tests for [DeployStateMachine]'s transition matrix.
class DeployStateMachineTest {

    private final DeployStateMachine sm = new DeployStateMachine();

    @Test
    @DisplayName("happy path traverses full chain")
    void happyPathTraversesFullChain() {
        assertThat(sm.successorOnSuccess(DeployState.PLANNED)).isEqualTo(DeployState.STOPPED);
        assertThat(sm.successorOnSuccess(DeployState.STOPPED)).isEqualTo(DeployState.UPGRADED);
        assertThat(sm.successorOnSuccess(DeployState.UPGRADED)).isEqualTo(DeployState.STARTED);
        assertThat(sm.successorOnSuccess(DeployState.STARTED)).isEqualTo(DeployState.READY);
        assertThat(sm.successorOnSuccess(DeployState.READY)).isEqualTo(DeployState.VERIFIED);
        assertThat(sm.successorOnSuccess(DeployState.VERIFIED)).isEqualTo(DeployState.ADVANCED);
        assertThat(sm.successorOnSuccess(DeployState.ADVANCED)).isNull();
    }

    @Test
    @DisplayName("terminal states have no action")
    void terminalStatesHaveNoAction() {
        assertThat(sm.actionFor(DeployState.ADVANCED))
            .isEqualTo(DeployStateMachine.StepAction.NONE);
        assertThat(sm.actionFor(DeployState.ABORTED))
            .isEqualTo(DeployStateMachine.StepAction.NONE);
        assertThat(sm.actionFor(DeployState.ROLLED_BACK))
            .isEqualTo(DeployStateMachine.StepAction.NONE);
    }

    @Test
    @DisplayName("valid transition planned to stopped")
    void validTransitionPlannedToStopped() {
        assertThat(sm.isValidTransition(DeployState.PLANNED, DeployState.STOPPED)).isTrue();
    }

    @Test
    @DisplayName("invalid transition planned to advanced rejected")
    void invalidTransitionPlannedToAdvancedRejected() {
        assertThat(sm.isValidTransition(DeployState.PLANNED, DeployState.ADVANCED)).isFalse();
    }

    @Test
    @DisplayName("started can fail")
    void startedCanFail() {
        assertThat(sm.isValidTransition(DeployState.STARTED, DeployState.STARTUP_FAILED)).isTrue();
    }

    @Test
    @DisplayName("aborted is terminal no further transitions")
    void abortedIsTerminalNoFurtherTransitions() {
        assertThat(sm.isValidTransition(DeployState.ABORTED, DeployState.PLANNED)).isFalse();
        assertThat(sm.isTerminal(DeployState.ABORTED)).isTrue();
    }

    @Test
    @DisplayName("startup failed can retry or rollback")
    void startupFailedCanRetryOrRollback() {
        assertThat(sm.isValidTransition(DeployState.STARTUP_FAILED, DeployState.PLANNED)).isTrue();
        assertThat(sm.isValidTransition(DeployState.STARTUP_FAILED, DeployState.ROLLED_BACK))
            .isTrue();
    }

    @Test
    @DisplayName("action for each state is imperative")
    void actionForEachStateIsImperative() {
        assertThat(sm.actionFor(DeployState.PLANNED))
            .isEqualTo(DeployStateMachine.StepAction.STOP_OLD_PROCESS);
        assertThat(sm.actionFor(DeployState.STARTED))
            .isEqualTo(DeployStateMachine.StepAction.AWAIT_HEALTH_UP);
        assertThat(sm.actionFor(DeployState.VERIFIED))
            .isEqualTo(DeployStateMachine.StepAction.WRITE_ADVANCED);
    }
}
