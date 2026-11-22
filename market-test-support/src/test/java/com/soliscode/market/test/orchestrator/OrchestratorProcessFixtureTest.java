/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.orchestrator;

import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// The orchestrator fixture's checks and process shutdown, without starting a process.
@Tag("unit")
class OrchestratorProcessFixtureTest {

    private static final Duration GRACE = Duration.ofMillis(10);

    @Test
    void startRefusesABuilderMissingAPathOrAPort() {
        assertThatThrownBy(() -> OrchestratorProcessFixture.builder().start())
                .isInstanceOf(IllegalStateException.class).hasMessage("manifestTemplate required");
        assertThatThrownBy(() -> complete().coordinatorPort(0).start())
                .isInstanceOf(IllegalStateException.class).hasMessage("coordinatorPort required");
        assertThatThrownBy(() -> complete().start())
                .isInstanceOf(IllegalStateException.class).hasMessage("agentPort required");
    }

    @Test
    void theAgentsAreThoseGivenOrOneOnTheAgentPort() {
        assertThat(complete().agentPort(9001).agentHosts()).containsExactly(java.util.Map.entry("host-1", 9001));
        assertThat(complete().agentHost("h2", 9102).agentHost("h1", 9101).agentHosts())
                .containsExactly(java.util.Map.entry("h2", 9102), java.util.Map.entry("h1", 9101));
    }

    @Test
    void aProcessAlreadyGoneIsLeftAlone() {
        Process process = mock(Process.class);

        OrchestratorProcessFixture.stopProcess(process, "agent", GRACE);

        verify(process, never()).destroy();
    }

    @Test
    void aProcessThatExitsOnSigtermIsNotKilled() throws InterruptedException {
        Process process = alive();
        when(process.waitFor(anyLong(), eq(TimeUnit.MILLISECONDS))).thenReturn(true);

        OrchestratorProcessFixture.stopProcess(process, "agent", GRACE);

        verify(process).destroy();
        verify(process, never()).destroyForcibly();
    }

    @Test
    void aProcessThatOutlivesTheGraceIsKilled() throws InterruptedException {
        Process process = alive();
        when(process.waitFor(anyLong(), eq(TimeUnit.MILLISECONDS))).thenReturn(false);

        OrchestratorProcessFixture.stopProcess(process, "coordinator", GRACE);

        verify(process).destroyForcibly();
    }

    @Test
    void anInterruptedWaitKillsTheProcessAndKeepsTheInterrupt() throws InterruptedException {
        Process process = alive();
        when(process.waitFor(anyLong(), eq(TimeUnit.MILLISECONDS))).thenThrow(new InterruptedException());
        try {
            OrchestratorProcessFixture.stopProcess(process, "agent", GRACE);

            verify(process).destroyForcibly();
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    private static OrchestratorProcessFixture.Builder complete() {
        Path p = Path.of("/tmp/none");
        return OrchestratorProcessFixture.builder().manifestTemplate(p).marketAppJar(p).orchestratorJar(p)
                .workDir(p).configOverlay(p).coordinatorPort(9000);
    }

    private static Process alive() {
        Process process = mock(Process.class);
        when(process.isAlive()).thenReturn(true);
        return process;
    }
}
