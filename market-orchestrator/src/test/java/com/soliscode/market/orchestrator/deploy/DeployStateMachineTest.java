package com.soliscode.market.orchestrator.deploy;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Unit tests for [DeployStateMachine]'s transition matrix.
class DeployStateMachineTest {

    private final DeployStateMachine sm = new DeployStateMachine();

    @Test
    void happyPath_traverses_full_chain() {
        assertThat(sm.successorOnSuccess(DeployState.PLANNED)).isEqualTo(DeployState.STOPPED);
        assertThat(sm.successorOnSuccess(DeployState.STOPPED)).isEqualTo(DeployState.UPGRADED);
        assertThat(sm.successorOnSuccess(DeployState.UPGRADED)).isEqualTo(DeployState.STARTED);
        assertThat(sm.successorOnSuccess(DeployState.STARTED)).isEqualTo(DeployState.READY);
        assertThat(sm.successorOnSuccess(DeployState.READY)).isEqualTo(DeployState.VERIFIED);
        assertThat(sm.successorOnSuccess(DeployState.VERIFIED)).isEqualTo(DeployState.ADVANCED);
        assertThat(sm.successorOnSuccess(DeployState.ADVANCED)).isNull();
    }

    @Test
    void terminal_states_have_no_action() {
        assertThat(sm.actionFor(DeployState.ADVANCED))
            .isEqualTo(DeployStateMachine.StepAction.NONE);
        assertThat(sm.actionFor(DeployState.ABORTED))
            .isEqualTo(DeployStateMachine.StepAction.NONE);
        assertThat(sm.actionFor(DeployState.ROLLED_BACK))
            .isEqualTo(DeployStateMachine.StepAction.NONE);
    }

    @Test
    void valid_transition_planned_to_stopped() {
        assertThat(sm.isValidTransition(DeployState.PLANNED, DeployState.STOPPED)).isTrue();
    }

    @Test
    void invalid_transition_planned_to_advanced_rejected() {
        assertThat(sm.isValidTransition(DeployState.PLANNED, DeployState.ADVANCED)).isFalse();
    }

    @Test
    void started_can_fail() {
        assertThat(sm.isValidTransition(DeployState.STARTED, DeployState.STARTUP_FAILED)).isTrue();
    }

    @Test
    void aborted_is_terminal_no_further_transitions() {
        assertThat(sm.isValidTransition(DeployState.ABORTED, DeployState.PLANNED)).isFalse();
        assertThat(sm.isTerminal(DeployState.ABORTED)).isTrue();
    }

    @Test
    void startup_failed_can_retry_or_rollback() {
        assertThat(sm.isValidTransition(DeployState.STARTUP_FAILED, DeployState.PLANNED)).isTrue();
        assertThat(sm.isValidTransition(DeployState.STARTUP_FAILED, DeployState.ROLLED_BACK))
            .isTrue();
    }

    @Test
    void action_for_each_state_is_imperative() {
        assertThat(sm.actionFor(DeployState.PLANNED))
            .isEqualTo(DeployStateMachine.StepAction.STOP_OLD_PROCESS);
        assertThat(sm.actionFor(DeployState.STARTED))
            .isEqualTo(DeployStateMachine.StepAction.AWAIT_HEALTH_UP);
        assertThat(sm.actionFor(DeployState.VERIFIED))
            .isEqualTo(DeployStateMachine.StepAction.WRITE_ADVANCED);
    }
}
