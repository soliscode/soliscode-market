/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Stream;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.app.config.AeronClientTerminationGuard;
import com.soliscode.market.test.BootJars;
import com.soliscode.market.test.SharedPortAllocator;

import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0225 — a real venue process whose Aeron clients lose their media driver, or which is
/// paused for longer than the Aeron driver timeout, ends in an orderly way and never by
/// `SIGSEGV`.
///
/// Before T-0225 either event made the venue's Aeron clients terminate and unmap their buffers
/// while Artio's framer was still reading them: the JVM died with a segmentation fault, exit
/// code 134, and no line in the venue's log said why (#224).
///
/// Each test spawns `market-app` as its own process (Topology A, driver timeout shortened to
/// 2 s) and observes it from outside: exit code, log, and the absence of a JVM crash report.
class AeronClientTerminationSystemTest {

    private static final Duration BOOT_TIMEOUT = Duration.ofSeconds(90);
    private static final Duration EXIT_TIMEOUT = Duration.ofSeconds(60);
    private static final Duration PAUSE = Duration.ofSeconds(6);
    private static final Duration SETTLE = Duration.ofSeconds(12);
    private static final int JVM_CRASH_EXIT_CODE = 134;
    private static final List<String> JVM_FLAGS = List.of(
            "--enable-preview",
            "--sun-misc-unsafe-memory-access=allow",
            "-XX:+EnableDynamicAgentLoading",
            "-Xshare:off",
            "--add-exports", "java.base/jdk.internal.ref=ALL-UNNAMED",
            "--add-opens", "java.base/jdk.internal.misc=ALL-UNNAMED",
            "--add-opens", "java.base/sun.nio.ch=ALL-UNNAMED",
            "--add-opens", "java.base/java.lang.reflect=ALL-UNNAMED",
            "--add-opens", "java.base/java.lang=ALL-UNNAMED");

    @TempDir
    Path workDir;

    private @Nullable Process venue;
    private @Nullable MediaDriver externalDriver;

    @AfterEach
    void keepTheVenueLogs() throws IOException {
        // The working directory is temporary; keep the logs where a failed run can be read.
        Path kept = Path.of("target", "aeron-client-termination-logs");
        Files.createDirectories(kept);
        try (Stream<Path> files = Files.list(workDir)) {
            for (final Path file : files.filter(f -> f.getFileName().toString().endsWith(".log")).toList()) {
                Files.copy(file, kept.resolve(file.getFileName()), StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    @AfterEach
    void stopEverything() {
        Process process = venue;
        if (process != null && process.isAlive()) {
            process.destroyForcibly();
        }
        MediaDriver driver = externalDriver;
        if (driver != null) {
            driver.close();
        }
    }

    /// The media driver dies under a running venue. Deterministic: the venue uses an external
    /// driver that the test owns and closes. The venue's Aeron clients time the driver out; the
    /// venue logs the cause and exits with the documented code through its normal shutdown.
    @Test
    @DisplayName("when the media driver dies the venue logs the cause and exits in an orderly way")
    void whenTheMediaDriverDiesTheVenueLogsTheCauseAndExitsInAnOrderlyWay() throws Exception {
        Path aeronDir = workDir.resolve("aeron-external");
        externalDriver = MediaDriver.launch(new MediaDriver.Context()
                .aeronDirectoryName(aeronDir.toString())
                .threadingMode(ThreadingMode.SHARED)
                .dirDeleteOnStart(true));
        Path log = workDir.resolve("venue-driver-dies.log");
        Process process = spawnVenue(log, freePort(),
                "--market.artio.external-driver=true",
                "--market.artio.aeron-directory=" + aeronDir);
        awaitBoot(process, log);

        externalDriver.close();

        assertThat(process.waitFor(EXIT_TIMEOUT.toSeconds(), TimeUnit.SECONDS))
                .as("the venue stops on its own after losing its media driver; log tail:%n%s", tail(log))
                .isTrue();
        assertThat(process.exitValue())
                .as("exit code; log tail:%n%s", tail(log))
                .isEqualTo(AeronClientTerminationGuard.EXIT_CODE);
        String output = Files.readString(log);
        assertThat(output).contains("has terminated").contains("DriverTimeoutException");
        assertNoJvmCrash(output);
    }

    /// The venue is paused (`SIGSTOP`) for three times its driver timeout and resumed. Its media
    /// driver is embedded, so driver and clients are paused together; on resume either the
    /// driver's keepalive is refreshed first and the venue carries on, or a client sees the
    /// stale keepalive first and the venue stops in an orderly way. Both are acceptable. A
    /// segmentation fault is not.
    @Test
    @DisplayName("after a pause longer than the driver timeout the venue carries on or exits in an orderly way")
    void afterAPauseLongerThanTheDriverTimeoutTheVenueCarriesOnOrExitsInAnOrderlyWay() throws Exception {
        int orderEntryPort = freePort();
        Path log = workDir.resolve("venue-paused.log");
        Process process = spawnVenue(log, orderEntryPort);
        awaitBoot(process, log);

        signal(process, "STOP");
        LockSupport.parkNanos(PAUSE.toNanos());
        signal(process, "CONT");

        // Give the venue time to notice (or not), then see which way it went.
        process.waitFor(SETTLE.toSeconds(), TimeUnit.SECONDS);
        if (Files.readString(log).contains("has terminated")) {
            assertThat(process.waitFor(EXIT_TIMEOUT.toSeconds(), TimeUnit.SECONDS))
                    .as("a venue that is stopping does stop; log tail:%n%s", tail(log)).isTrue();
        }
        String output = Files.readString(log);
        assertNoJvmCrash(output);
        if (!process.isAlive()) {
            assertThat(process.exitValue())
                    .as("exit code after the pause; log tail:%n%s", tail(log))
                    .isEqualTo(AeronClientTerminationGuard.EXIT_CODE);
            assertThat(output).contains("has terminated");
        } else {
            assertThat(process.isAlive()).isTrue();
            assertThat(output).doesNotContain("has terminated");
            assertThat(acceptsConnections(orderEntryPort))
                    .as("a venue that rode out the pause still accepts order-entry connections")
                    .isTrue();
        }
    }

    // ----- helpers -----

    private Process spawnVenue(final Path log, final int orderEntryPort, final String... extraArguments)
            throws IOException {
        List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.addAll(JVM_FLAGS);
        // T-0262: the venue's working files go in this fork's temporary folder, removed after the
        // run; the venue is killed here, so it cannot remove them itself.
        command.add("-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"));
        command.add("-jar");
        command.add(locateMarketAppBootJar().toString());
        // The topology-a profile file lives with the system tests.
        command.add("--spring.config.additional-location=optional:file:"
                + Path.of("target", "test-classes").toAbsolutePath() + "/");
        command.add("--spring.profiles.active=topology-a");
        command.add("--market.order-entry.port=" + orderEntryPort);
        command.add("--market.market-data.port=" + freePort());
        command.add("--market.drop-copy.port=" + freePort());
        command.add("--market.drop-copy.store-path=" + workDir.resolve("dc-store"));
        command.add("--market.transport.type=IN_PROCESS");
        command.add("--market.persistence.enabled=false");
        command.add("--market.metrics.enabled=false");
        // The venue's web server (admin REST) defaults to 8080, which another process on the
        // machine may hold; let it take any free port.
        command.add("--server.port=0");
        // Short timeouts so the test does not have to wait a minute.
        command.add("--market.artio.driver-timeout-seconds=2");
        command.add("--market.artio.termination-shutdown-timeout-seconds=20");
        command.addAll(List.of(extraArguments));
        Files.writeString(log, "=== launch: " + String.join(" ", command) + "\n",
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        Process process = new ProcessBuilder(command)
                .directory(workDir.toFile())
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile()))
                .start();
        venue = process;
        return process;
    }

    private static void awaitBoot(final Process process, final Path log) throws IOException {
        long deadline = System.nanoTime() + BOOT_TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            String output = Files.readString(log);
            if (output.contains("Started MarketApplication")) {
                return;
            }
            if (!process.isAlive()) {
                throw new AssertionError("venue exited during boot with " + process.exitValue() + "\n" + tail(log));
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(200));
        }
        throw new AssertionError("venue did not boot within " + BOOT_TIMEOUT + "\n" + tail(log));
    }

    private void assertNoJvmCrash(final String output) throws IOException {
        assertThat(output).doesNotContain("SIGSEGV").doesNotContain("A fatal error has been detected");
        try (Stream<Path> files = Files.list(workDir)) {
            assertThat(files.map(p -> p.getFileName().toString()).filter(n -> n.startsWith("hs_err_pid")))
                    .as("JVM crash reports in the venue's working directory").isEmpty();
        }
        Process process = venue;
        if (process != null && !process.isAlive()) {
            assertThat(process.exitValue()).as("not a JVM abort").isNotEqualTo(JVM_CRASH_EXIT_CODE);
        }
    }

    private static void signal(final Process process, final String name) throws IOException, InterruptedException {
        Process kill = new ProcessBuilder("kill", "-" + name, Long.toString(process.pid())).inheritIO().start();
        assertThat(kill.waitFor()).as("kill -%s", name).isZero();
    }

    private static boolean acceptsConnections(final int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("localhost", port), 2_000);
            return true;
        } catch (final IOException e) {
            return false;
        }
    }

    /// A port from this fork's own range (T-0158): a port merely probed as free can be taken by
    /// another fork during the seconds the venue needs to boot.
    private static int freePort() {
        return SharedPortAllocator.allocate();
    }

    private static Path locateMarketAppBootJar() {
        String configured = System.getProperty("market.app.boot.jar");
        if (configured != null && !configured.isBlank()) {
            return Path.of(configured);
        }
        Path candidate = BootJars.in(Path.of("..", "market-app", "target"), "market-app");
        if (!Files.exists(candidate)) {
            throw new IllegalStateException("market-app boot jar not found at " + candidate
                    + "; run the gated install from the repository root first");
        }
        return candidate;
    }

    private static String tail(final Path log) throws IOException {
        List<String> lines = Files.readAllLines(log, StandardCharsets.UTF_8);
        return String.join("\n", lines.subList(Math.max(0, lines.size() - 40), lines.size()));
    }
}
