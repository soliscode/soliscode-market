/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.agent;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Unit tests for [ProcessSupervisor]'s start, reattach and crash paths, with short-lived `sh`
/// children. (ProcessSupervisorIT covers the signal paths.)
@Tag("unit")
class ProcessSupervisorTest {

    @TempDir
    @SuppressWarnings("NullAway.Init")
    Path dir;

    private final List<String> events = new CopyOnWriteArrayList<>();
    private ProcessSupervisor supervisor = supervisor(3);

    @AfterEach
    void tearDown() {
        for (final SupervisedProcess process : supervisor.all()) {
            supervisor.stop(process.role());
        }
    }

    @Test
    @DisplayName("a role already running is not started twice")
    void aRunningRoleIsNotStartedTwice() {
        supervisor.start("sleeper", List.of("sh", "-c", "sleep 30"));
        assertThatThrownBy(() -> supervisor.start("sleeper", List.of("sh", "-c", "sleep 30")))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("Process already running for role sleeper");
        assertThat(supervisor.stop("sleeper")).isTrue();
        awaitTrue(() -> events.contains("sleeper:STOPPED"));
        assertThat(supervisor.start("sleeper", List.of("sh", "-c", "sleep 30")).isRunning())
            .as("a stopped role starts again").isTrue();
        assertThat(events).containsExactly("sleeper:STARTED", "sleeper:STOPPED", "sleeper:STARTED");
    }

    @Test
    @DisplayName("a command that cannot be launched is a start failure")
    void anUnlaunchableCommandFails() {
        assertThatThrownBy(() -> supervisor.start("ghost", List.of(dir.resolve("no-such-binary").toString())))
            .isInstanceOf(UncheckedIOException.class)
            .hasMessage("Failed to start process for role ghost")
            .hasCauseInstanceOf(IOException.class);
        assertThat(events).containsExactly("ghost:START_FAILED");
    }

    @Test
    @DisplayName("a crash restarts the role until its breaker opens, which then refuses a start")
    void crashesRestartUntilTheBreakerOpens() {
        supervisor = supervisor(2);
        supervisor.start("flaky", List.of("sh", "-c", "exit 1"));
        awaitTrue(() -> events.contains("flaky:CIRCUIT_OPEN"));
        // A child may exit before its start is recorded, so only the events, not their order, are fixed.
        assertThat(events).containsExactlyInAnyOrder("flaky:STARTED", "flaky:RESTARTING_AFTER_CRASH",
            "flaky:STARTED", "flaky:CIRCUIT_OPEN");
        assertThatThrownBy(() -> supervisor.start("flaky", List.of("sh", "-c", "exit 1")))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("Circuit breaker open for role flaky; operator must `restart --force` to reset");

        supervisor.resetBreaker("flaky");
        assertThat(events).endsWith("flaky:CIRCUIT_RESET");
        assertThat(supervisor.breaker("flaky").orElseThrow().isOpen()).isFalse();
    }

    @Test
    @DisplayName("a restart that cannot launch the command again is a start failure")
    void aFailedRestartIsAStartFailure() throws IOException {
        Path script = dir.resolve("once.sh");
        Files.writeString(script, "#!/bin/sh\nrm -f \"$0\"\nexit 1\n");
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));
        supervisor.start("once", List.of(script.toString()));
        awaitTrue(() -> events.size() >= 4);
        // The relaunch fails (the script removed itself): the start records it, and so does the restart.
        assertThat(events).containsExactlyInAnyOrder("once:STARTED", "once:RESTARTING_AFTER_CRASH",
            "once:START_FAILED", "once:START_FAILED");
    }

    @Test
    @DisplayName("a live pid is reattached to, a dead one is started afresh")
    void reattach() throws IOException, InterruptedException {
        Process orphan = new ProcessBuilder("sh", "-c", "sleep 30").start();
        SupervisedProcess attached = supervisor.reattach("orphan", orphan.pid(), List.of("sh", "-c", "sleep 30"));
        assertThat(attached.pid()).isEqualTo(orphan.pid());
        assertThat(attached.isRunning()).isTrue();
        assertThat(events).containsExactly("orphan:REATTACHED");

        Process exited = new ProcessBuilder("sh", "-c", "exit 0").start();
        exited.waitFor();
        SupervisedProcess fresh = supervisor.reattach("sleeper", exited.pid(), List.of("sh", "-c", "sleep 30"));
        assertThat(fresh.pid()).isNotEqualTo(exited.pid());
        assertThat(events).endsWith("sleeper:STARTED");
    }

    @Test
    @DisplayName("a start removes an earlier run's readiness file and writes output to the role's log")
    void readinessFileAndLog() throws IOException {
        Path readiness = dir.resolve("ready");
        Files.writeString(readiness, "old");
        Path logs = dir.resolve("logs");
        supervisor = new ProcessSupervisor(Duration.ofSeconds(2),
            () -> new CircuitBreaker(3, Duration.ofMinutes(5)), (role, event) -> events.add(role + ":" + event), logs);
        SupervisedProcess process = supervisor.start("talker", List.of("sh", "-c", "echo hello; exec sleep 30", "sh",
            SupervisedProcess.READINESS_FILE_OPTION + readiness));
        assertThat(readiness).doesNotExist();
        assertThat(process.isReady()).isFalse();
        awaitTrue(() -> logContains(logs.resolve("talker.log"), "hello"));
    }

    private static boolean logContains(final Path log, final String text) {
        try {
            return Files.exists(log) && Files.readString(log).contains(text);
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Test
    @DisplayName("T-0522: fenced exits (status 71) restart the role without opening its breaker")
    void fencedExitsAreNotCounted() throws IOException {
        supervisor = supervisor(2);
        Path count = dir.resolve("count");
        Path script = dir.resolve("fenced.sh");
        // Exits 71 on its first three runs (more than the breaker's limit of 2), then stays up.
        Files.writeString(script, "#!/bin/sh\necho x >> \"" + count + "\"\n"
            + "if [ \"$(wc -l < \"" + count + "\")\" -le 3 ]; then exit 71; fi\nexec sleep 30\n");
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));
        supervisor.start("gateway", List.of(script.toString()));
        awaitTrue(() -> events.stream().filter("gateway:STARTED"::equals).count() == 4);
        assertThat(events).containsExactlyInAnyOrder("gateway:STARTED", "gateway:RESTARTING_AFTER_FENCE",
            "gateway:STARTED", "gateway:RESTARTING_AFTER_FENCE", "gateway:STARTED",
            "gateway:RESTARTING_AFTER_FENCE", "gateway:STARTED");
        assertThat(supervisor.breaker("gateway").orElseThrow().isOpen()).isFalse();
        assertThat(supervisor.get("gateway").orElseThrow().isRunning()).isTrue();
    }

    @Test
    @DisplayName("T-0522: an exit's status is recorded, and any status but 71 counts as a crash")
    void anExitStatusIsRecordedAndCounted() {
        supervisor = supervisor(1);
        supervisor.start("failing", List.of("sh", "-c", "exit 72"));
        awaitTrue(() -> events.contains("failing:CIRCUIT_OPEN"));
        assertThat(events).containsExactly("failing:STARTED", "failing:CIRCUIT_OPEN");
        assertThat(supervisor.get("failing").orElseThrow().lastExitCode()).contains(72);
    }

    private ProcessSupervisor supervisor(final int breakerThreshold) {
        return new ProcessSupervisor(Duration.ofSeconds(2),
            () -> new CircuitBreaker(breakerThreshold, Duration.ofMinutes(5)),
            (role, event) -> events.add(role + ":" + event));
    }

    private static void awaitTrue(final BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("condition not met within 10 s");
            }
            LockSupport.parkNanos(Duration.ofMillis(10).toNanos());
        }
    }
}
