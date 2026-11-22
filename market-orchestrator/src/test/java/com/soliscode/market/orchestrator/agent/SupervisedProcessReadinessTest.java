/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.agent;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0092 — a process that declares a readiness file is ready once the file exists; any other
/// process is ready once it runs.
class SupervisedProcessReadinessTest {

    @TempDir
    Path dir;

    @Test
    @DisplayName("a process without a readiness file is ready while it runs")
    void aProcessWithoutAReadinessFileIsReadyWhileItRuns() {
        SupervisedProcess process = new SupervisedProcess("session-active", List.of("java", "-jar", "app.jar"));

        assertThat(process.readinessFile()).isEmpty();
        assertThat(process.isReady()).as("not started").isFalse();
        assertThat(process.withHandle(ProcessHandle.current(), System.nanoTime()).isReady()).isTrue();
    }

    @Test
    @DisplayName("a process with a readiness file is ready once the file exists")
    void aProcessWithAReadinessFileIsReadyOnceTheFileExists() throws IOException {
        Path file = dir.resolve("ready").resolve("host-1-matching-member");
        SupervisedProcess process = new SupervisedProcess("matching-member", List.of("java", "-jar", "app.jar",
                SupervisedProcess.READINESS_FILE_OPTION + file)).withHandle(ProcessHandle.current(), System.nanoTime());

        assertThat(process.readinessFile()).contains(file);
        assertThat(process.isReady()).as("running, file not written").isFalse();
        Files.createDirectories(file.getParent());
        Files.writeString(file, "FOLLOWER");
        assertThat(process.isReady()).isTrue();
    }
}
