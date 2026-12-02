/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.ThreadLocalRandom;

import org.agrona.CloseHelper;
import org.jspecify.annotations.Nullable;

import io.aeron.Aeron;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;

/// The spike's multi-process runs: cluster members (or the baseline matching process) as child
/// JVMs, each with its own heap, GC and media driver, so that a kill is a real crash (`kill -9`: no
/// end of stream, the followers wait out the leader's heartbeat timeout) and a pause is a real
/// stall (`SIGSTOP`). The test process holds the clients and consumers, on its own media driver.
final class SpikeProcesses implements AutoCloseable {

    private static final List<String> JVM_OPTIONS = List.of(
            "--enable-preview", "--sun-misc-unsafe-memory-access=allow",
            "--add-exports", "java.base/jdk.internal.ref=ALL-UNNAMED",
            "--add-opens", "java.base/jdk.internal.misc=ALL-UNNAMED",
            "--add-opens", "java.base/sun.nio.ch=ALL-UNNAMED",
            "--add-opens", "java.base/java.lang=ALL-UNNAMED",
            "-Xms1g", "-Xmx1g", "-XX:+AlwaysPreTouch");

    private final Path dir;
    private final int basePort;
    private final int memberCount;
    private final String idle;
    private final long heartbeatTimeoutMs;
    private final List<@Nullable Process> processes = new ArrayList<>();
    private final MediaDriver clientDriver;
    private final Aeron clientAeron;

    /// Prepares a run; nothing is started yet.
    ///
    /// @param dirArg the run's directory
    /// @param memberCountArg how many members a cluster has
    /// @param idleArg the members' idle strategy
    /// @param heartbeatTimeoutMsArg the leader heartbeat timeout
    SpikeProcesses(final Path dirArg, final int memberCountArg, final String idleArg,
            final long heartbeatTimeoutMsArg) {
        this.dir = dirArg;
        this.memberCount = memberCountArg;
        this.idle = idleArg;
        this.heartbeatTimeoutMs = heartbeatTimeoutMsArg;
        this.basePort = 30_000 + 50 * ThreadLocalRandom.current().nextInt(300);
        for (int i = 0; i < memberCountArg; i++) {
            processes.add(null);
        }
        this.clientDriver = MediaDriver.launch(new MediaDriver.Context()
                .aeronDirectoryName(new File(dirArg.toFile(), "client-driver").getAbsolutePath())
                .threadingMode(ThreadingMode.SHARED)
                .dirDeleteOnStart(true)
                .dirDeleteOnShutdown(true));
        this.clientAeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(clientDriver.aeronDirectoryName()));
    }

    /// Starts every member, fresh.
    void startCluster() {
        for (int i = 0; i < memberCount; i++) {
            startMember(i, true);
        }
    }

    /// Starts one member.
    ///
    /// @param index the member
    /// @param fresh whether it starts without its log and snapshots
    void startMember(final int index, final boolean fresh) {
        processes.set(index, launch("member-" + index, List.of("member", Integer.toString(index),
                Integer.toString(memberCount), Integer.toString(basePort),
                dir.resolve("member-" + index).toString(), Boolean.toString(fresh), idle,
                Long.toString(heartbeatTimeoutMs), outputChannel(), statusFile(index).toString())));
    }

    /// Starts today's matching process on the Aeron matching channel, in member slot 0.
    void startBaseline() {
        processes.set(0, launch("baseline", List.of("baseline", Integer.toString(commandsPort()),
                Integer.toString(eventsPort()), dir.resolve("baseline").toString(), idle, statusFile(0).toString())));
    }

    /// The baseline's commands port.
    ///
    /// @return the port
    int commandsPort() {
        return basePort + 45;
    }

    /// The baseline's events port.
    ///
    /// @return the port
    int eventsPort() {
        return basePort + 46;
    }

    /// The output stream's channel at the consumer.
    ///
    /// @return the channel
    String outputChannel() {
        return "aeron:udp?endpoint=localhost:" + (basePort + 40) + "|so-rcvbuf=2m|rcv-wnd=2m";
    }

    /// The members' ingress endpoints.
    ///
    /// @return the endpoints
    String ingressEndpoints() {
        return MatchingClusterMember.Spec.ingressEndpoints(java.util.Collections.nCopies(memberCount, "localhost"),
                basePort);
    }

    /// The consumers' Aeron client.
    ///
    /// @return the client
    Aeron clientAeron() {
        return clientAeron;
    }

    /// A client for a producer.
    ///
    /// @param producerId the producer
    /// @param epoch its epoch
    /// @param listener receives acks
    /// @return the client
    ClusterCommandClient client(final int producerId, final int epoch,
            final ClusterCommandClient.AckListener listener) {
        return ClusterCommandClient.connect(clientDriver.aeronDirectoryName(), ingressEndpoints(),
                "aeron:udp?endpoint=localhost:0", producerId, epoch, 1 << 16,
                Duration.ofMillis(Math.max(500, heartbeatTimeoutMs)).toNanos(), listener);
    }

    /// A member's last status.
    ///
    /// @param index the member
    /// @return its status, empty before the first report
    Properties statusOf(final int index) {
        Properties properties = new Properties();
        Path file = statusFile(index);
        if (Files.exists(file)) {
            try (var in = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                properties.load(in);
            } catch (final IOException e) {
                // Mid-rename: an empty status this time.
                return new Properties();
            }
        }
        return properties;
    }

    /// A number from a member's status.
    ///
    /// @param index the member
    /// @param key the field
    /// @return the value, or -1 if not reported yet
    long number(final int index, final String key) {
        String value = statusOf(index).getProperty(key);
        return value == null ? -1L : Long.parseLong(value);
    }

    /// A member's role.
    ///
    /// @param index the member
    /// @return its role, or an empty string
    String role(final int index) {
        return statusOf(index).getProperty("role", "");
    }

    /// The running members' indexes.
    ///
    /// @return the indexes
    List<Integer> running() {
        List<Integer> running = new ArrayList<>();
        for (int i = 0; i < memberCount; i++) {
            Process process = processes.get(i);
            if (process != null && process.isAlive()) {
                running.add(i);
            }
        }
        return running;
    }

    /// Waits for a leader among the running members.
    ///
    /// @param timeout how long
    /// @param work polled meanwhile
    /// @return the leader's index
    int awaitLeader(final Duration timeout, final Runnable work) {
        int[] leader = {-1};
        SpikeCluster.await(() -> {
            for (final int i : running()) {
                if ("LEADER".equals(role(i))) {
                    leader[0] = i;
                    return true;
                }
            }
            return false;
        }, timeout, () -> {
            work.run();
            SpikeCluster.pause(5);
        }, "a leader");
        return leader[0];
    }

    /// Kills a member outright (`kill -9`).
    ///
    /// @param index the member
    void kill(final int index) {
        Process process = processes.get(index);
        if (process != null) {
            process.destroyForcibly();
            try {
                process.waitFor();
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        processes.set(index, null);
        try {
            Files.deleteIfExists(statusFile(index));
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /// Stops (`SIGSTOP`) or continues (`SIGCONT`) a member's process.
    ///
    /// @param index the member
    /// @param stop whether to stop it
    void signal(final int index, final boolean stop) {
        Process process = processes.get(index);
        if (process == null) {
            return;
        }
        try {
            new ProcessBuilder("kill", stop ? "-STOP" : "-CONT", Long.toString(process.pid())).inheritIO().start()
                    .waitFor();
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        for (int i = 0; i < processes.size(); i++) {
            signal(i, false);
            kill(i);
        }
        CloseHelper.quietClose(clientAeron);
        CloseHelper.quietClose(clientDriver);
    }

    /// T-0533: asks a member to fill its output recording from the log now.
    ///
    /// @param index the member
    void askFill(final int index) {
        try {
            Files.writeString(SpikeProcessMain.fillFile(statusFile(index)), "fill");
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /// T-0533: the control channel of a member's archive.
    ///
    /// @param index the member
    /// @return the channel
    String archiveControlChannel(final int index) {
        return "aeron:udp?endpoint=localhost:" + (basePort + 10 * index + 5);
    }

    /// T-0533: a channel on which a member's archive replays to a reader in this process.
    ///
    /// @return the channel
    String replayChannel() {
        return "aeron:udp?endpoint=localhost:" + (basePort + 47);
    }

    private Path statusFile(final int index) {
        return dir.resolve("status-" + index + ".properties");
    }

    private Process launch(final String name, final List<String> args) {
        List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.addAll(JVM_OPTIONS);
        command.add("-cp");
        command.add(System.getProperty("java.class.path"));
        command.add(SpikeProcessMain.class.getName());
        command.addAll(args);
        try {
            Files.createDirectories(dir);
            File log = dir.resolve(name + ".log").toFile();
            return new ProcessBuilder(command).redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.appendTo(log)).start();
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
