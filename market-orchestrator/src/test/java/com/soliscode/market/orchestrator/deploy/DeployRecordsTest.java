/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.deploy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Unit tests for the deploy layer's records ([DeployPlan], [DeployStepRecord],
/// [DeployPreconditionGate.DeployContext], [DeployDriver.ProcessRef]) and for [DeployHandle#await].
@Tag("unit")
class DeployRecordsTest {

    @Test
    @DisplayName("a plan requires a deploy id, processes and a positive manifest version, and copies its processes")
    void deployPlanValidation() {
        rejects(() -> new DeployPlan(null, List.of("p"), 1), "deployId required");
        rejects(() -> new DeployPlan(" ", List.of("p"), 1), "deployId required");
        rejects(() -> new DeployPlan("d", null, 1), "processIds must be non-empty");
        rejects(() -> new DeployPlan("d", List.of(), 1), "processIds must be non-empty");
        rejects(() -> new DeployPlan("d", List.of("p"), 0), "manifestVersion must be positive");
        List<String> processes = new ArrayList<>(List.of("h1:audit"));
        DeployPlan plan = new DeployPlan("d", processes, 1);
        processes.add("h2:audit");
        assertThat(plan.processIds()).containsExactly("h1:audit");
    }

    @Test
    @DisplayName("a step record requires its deploy, process, state and an attempt of at least one")
    void stepRecordValidation() {
        rejects(() -> new DeployStepRecord(null, "p", DeployState.PLANNED, 1, 0L, 0L, null), "deployId required");
        rejects(() -> new DeployStepRecord("", "p", DeployState.PLANNED, 1, 0L, 0L, null), "deployId required");
        rejects(() -> new DeployStepRecord("d", null, DeployState.PLANNED, 1, 0L, 0L, null), "processId required");
        rejects(() -> new DeployStepRecord("d", " ", DeployState.PLANNED, 1, 0L, 0L, null), "processId required");
        rejects(() -> new DeployStepRecord("d", "p", null, 1, 0L, 0L, null), "state required");
        rejects(() -> new DeployStepRecord("d", "p", DeployState.PLANNED, 0, 0L, 0L, null),
            "attemptNumber must be >= 1");
        assertThat(new DeployStepRecord("d", "p", DeployState.PLANNED, 1, 0L, 0L, null).attemptNumber())
            .isEqualTo(1);
    }

    @Test
    @DisplayName("a precondition context requires its deploy, process and current state")
    void deployContextValidation() {
        rejects(() -> new DeployPreconditionGate.DeployContext(null, "p", DeployState.PLANNED, 0L, 1, true, false),
            "deployId required");
        rejects(() -> new DeployPreconditionGate.DeployContext(" ", "p", DeployState.PLANNED, 0L, 1, true, false),
            "deployId required");
        rejects(() -> new DeployPreconditionGate.DeployContext("d", null, DeployState.PLANNED, 0L, 1, true, false),
            "processId required");
        rejects(() -> new DeployPreconditionGate.DeployContext("d", "", DeployState.PLANNED, 0L, 1, true, false),
            "processId required");
        rejects(() -> new DeployPreconditionGate.DeployContext("d", "p", null, 0L, 1, true, false),
            "currentState required");
    }

    @Test
    @DisplayName("a process ref requires a host and a role, and copies its command")
    void processRefValidation() {
        rejects(() -> new DeployDriver.ProcessRef(null, "r", List.of()), "hostId required");
        rejects(() -> new DeployDriver.ProcessRef(" ", "r", List.of()), "hostId required");
        rejects(() -> new DeployDriver.ProcessRef("h", null, List.of()), "role required");
        rejects(() -> new DeployDriver.ProcessRef("h", "", List.of()), "role required");
        List<String> command = new ArrayList<>(List.of("java"));
        DeployDriver.ProcessRef ref = new DeployDriver.ProcessRef("h", "r", command);
        command.add("-jar");
        assertThat(ref.command()).containsExactly("java");
    }

    @Test
    @DisplayName("await returns at once on each terminal state")
    void awaitReturnsOnEachTerminalState() {
        for (final DeployStatus.Overall terminal : List.of(DeployStatus.Overall.COMPLETED,
                DeployStatus.Overall.FAILED, DeployStatus.Overall.ABORTED)) {
            AtomicInteger polls = new AtomicInteger();
            DeployHandle handle = new DeployHandle("d", id -> {
                polls.incrementAndGet();
                return status(id, terminal);
            }, () -> { });
            assertThat(handle.await(Duration.ofMinutes(1)).overall()).isEqualTo(terminal);
            assertThat(polls).hasValue(1);
        }
    }

    @Test
    @DisplayName("await polls until the timeout while the deploy is not terminal, and returns the latest status")
    void awaitPollsUntilTimeout() {
        AtomicInteger polls = new AtomicInteger();
        DeployHandle handle = new DeployHandle("d", id -> {
            int n = polls.incrementAndGet();
            return status(id, n == 1 ? DeployStatus.Overall.PLANNED : DeployStatus.Overall.IN_PROGRESS);
        }, () -> { });
        assertThat(handle.await(Duration.ofMillis(150)).overall()).isEqualTo(DeployStatus.Overall.IN_PROGRESS);
        assertThat(polls.get()).isGreaterThanOrEqualTo(2);
    }

    @Test
    @DisplayName("await on a blocked deploy waits for it to complete")
    void awaitWaitsThroughBlocked() {
        AtomicInteger polls = new AtomicInteger();
        DeployHandle handle = new DeployHandle("d", id -> status(id, polls.incrementAndGet() < 2
            ? DeployStatus.Overall.BLOCKED : DeployStatus.Overall.COMPLETED), () -> { });
        assertThat(handle.await(Duration.ofSeconds(30)).overall()).isEqualTo(DeployStatus.Overall.COMPLETED);
        assertThat(polls).hasValue(2);
    }

    private static DeployStatus status(final String id, final DeployStatus.Overall overall) {
        return new DeployStatus(id, overall, null, List.of(), null, null);
    }

    private static void rejects(final ThrowingCallable construct, final String message) {
        assertThatThrownBy(construct).isInstanceOf(IllegalArgumentException.class).hasMessage(message);
    }
}
