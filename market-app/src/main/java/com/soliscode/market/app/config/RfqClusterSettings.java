/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.io.File;
import java.net.DatagramSocket;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.jspecify.annotations.Nullable;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

/// T-0614 (ADR 066, section 7): RFQ's cluster, as a process sees it (`market.rfq.cluster.*`).
///
/// - `mode`: `NONE` (Topology A: the engine in memory, as before), `LOCAL` (the application's Topologies B and C:
///   a one-member RFQ cluster in the session process, the gateway its producer 1), `REMOTE` (an orchestrated
///   gateway: a producer of the `rfq-member` processes), `MEMBER` (an orchestrated `rfq-member` process).
/// - `hosts`: the members' hosts, by member id (`LOCAL`: `localhost`); `base-port`: the cluster's first port
///   (member `i` uses `+ 10 i + 1..5`); `member-id`, `dir`: a member's own (`LOCAL`: 0 and
///   `<event-log-path>-rfq/cluster`).
/// - A gateway's `producer-id` (its gateway's number; `LOCAL`: 1), `replay-endpoint` (`host:port`, where the
///   members' archives replay RFQ's output to its copy) and `host` (its address, for the answers).
/// - `output-ring`: how many records each member keeps for replay (a power of two).
///
/// @param mode the mode
/// @param hosts the members' hosts
/// @param basePort the cluster's first port
/// @param memberId a member's id, 0 when not a member
/// @param dir a member's directory, `null` when not a member
/// @param producerId a gateway's producer id
/// @param replayEndpoint a gateway's replay endpoint
/// @param host a gateway's address
/// @param outputRing the output ring's records
/// @param leaderHeartbeatTimeoutMs the members' leader heartbeat timeout
public record RfqClusterSettings(Mode mode, List<String> hosts, int basePort, int memberId, @Nullable File dir,
        int producerId, String replayEndpoint, String host, int outputRing, long leaderHeartbeatTimeoutMs) {

    /// The setting that names the mode.
    public static final String MODE = "market.rfq.cluster.mode";
    /// The prefix of the settings.
    public static final String PREFIX = "market.rfq.cluster.";
    /// The application's one-member cluster's first port, unless set.
    public static final int DEFAULT_LOCAL_BASE_PORT = 40_400;
    /// The ports a one-member cluster takes: its member's `+ 1..5`, and the replays to its gateway's reader at `+ 9`.
    private static final int LOCAL_BLOCK = 10;

    /// Where RFQ runs.
    public enum Mode {
        /// The engine in memory, in the session process (Topology A).
        NONE,
        /// A one-member cluster in the session process, its gateway producer 1 (Topologies B and C).
        LOCAL,
        /// An orchestrated gateway, a producer of RFQ's cluster.
        REMOTE,
        /// An orchestrated member of RFQ's cluster.
        MEMBER;

        /// Whether RFQ runs on a cluster.
        ///
        /// @return `false` only for [#NONE]
        public boolean clustered() {
            return this != NONE;
        }
    }

    /// Copies the hosts.
    public RfqClusterSettings {
        hosts = List.copyOf(hosts);
    }

    /// The mode a process runs RFQ in: as set; unset, `LOCAL` with persistence and an event log (the
    /// application's Topologies B and C: ADR 054 decision 10, every persistent deployment uses the cluster log),
    /// `NONE` without (Topology A).
    ///
    /// @param environment the settings
    /// @return the mode
    public static Mode modeOf(final Environment environment) {
        String set = environment.getProperty(MODE);
        if (set != null && !set.isBlank()) {
            return Mode.valueOf(set.trim().toUpperCase(Locale.ROOT));
        }
        String eventLog = environment.getProperty("market.persistence.event-log-path", "");
        boolean persistent = Boolean.parseBoolean(environment.getProperty("market.persistence.enabled", "false"));
        return persistent && !eventLog.isBlank() ? Mode.LOCAL : Mode.NONE;
    }

    /// A bean of RFQ's engine in memory (mode `NONE`).
    public static final class InMemory implements Condition {
        /// Creates the condition.
        public InMemory() {
            // nothing to set
        }

        @Override
        public boolean matches(final ConditionContext context, final AnnotatedTypeMetadata metadata) {
            return modeOf(context.getEnvironment()) == Mode.NONE;
        }
    }

    /// A bean of any process on RFQ's cluster (every mode but `NONE`).
    public static final class Clustered implements Condition {
        /// Creates the condition.
        public Clustered() {
            // nothing to set
        }

        @Override
        public boolean matches(final ConditionContext context, final AnnotatedTypeMetadata metadata) {
            return modeOf(context.getEnvironment()).clustered();
        }
    }

    /// A bean of a gateway on RFQ's cluster (modes `LOCAL` and `REMOTE`).
    public static final class Gateway implements Condition {
        /// Creates the condition.
        public Gateway() {
            // nothing to set
        }

        @Override
        public boolean matches(final ConditionContext context, final AnnotatedTypeMetadata metadata) {
            Mode mode = modeOf(context.getEnvironment());
            return mode == Mode.LOCAL || mode == Mode.REMOTE;
        }
    }

    /// A bean of a member of RFQ's cluster (modes `LOCAL` and `MEMBER`).
    public static final class Member implements Condition {
        /// Creates the condition.
        public Member() {
            // nothing to set
        }

        @Override
        public boolean matches(final ConditionContext context, final AnnotatedTypeMetadata metadata) {
            Mode mode = modeOf(context.getEnvironment());
            return mode == Mode.LOCAL || mode == Mode.MEMBER;
        }
    }

    /// A bean of an orchestrated gateway (mode `REMOTE`).
    public static final class Remote implements Condition {
        /// Creates the condition.
        public Remote() {
            // nothing to set
        }

        @Override
        public boolean matches(final ConditionContext context, final AnnotatedTypeMetadata metadata) {
            return modeOf(context.getEnvironment()) == Mode.REMOTE;
        }
    }

    /// Reads the settings.
    ///
    /// @param environment the settings
    /// @param eventLogPath `market.persistence.event-log-path`, for a `LOCAL` member's directory
    /// @return the settings
    /// @throws IllegalStateException if a setting the mode needs is missing
    public static RfqClusterSettings from(final Environment environment, final @Nullable String eventLogPath) {
        Mode mode = modeOf(environment);
        boolean local = mode == Mode.LOCAL;
        List<String> hosts = local ? List.of("localhost")
                : List.of(environment.getProperty(PREFIX + "hosts", "localhost").split(","));
        Integer setPort = environment.getProperty(PREFIX + "base-port", Integer.class);
        int basePort = setPort != null ? setPort : local ? freeLocalBlock() : DEFAULT_LOCAL_BASE_PORT;
        File dir = null;
        if (local) {
            if (eventLogPath == null || eventLogPath.isBlank()) {
                throw new IllegalStateException(MODE + "=LOCAL needs market.persistence.event-log-path: RFQ's "
                        + "cluster keeps its directory beside it");
            }
            dir = new File(environment.getProperty(PREFIX + "dir", eventLogPath + "-rfq/cluster"));
        } else if (mode == Mode.MEMBER) {
            String path = environment.getProperty(PREFIX + "dir");
            if (path == null) {
                throw new IllegalStateException(PREFIX + "dir is required for an rfq-member");
            }
            dir = new File(path);
        }
        int producerId = environment.getProperty(PREFIX + "producer-id", Integer.class, 1);
        String host = environment.getProperty(PREFIX + "host", "localhost");
        return new RfqClusterSettings(mode, hosts, basePort, local ? 0
                : environment.getProperty(PREFIX + "member-id", Integer.class, 0), dir, producerId,
                environment.getProperty(PREFIX + "replay-endpoint", host + ":" + (basePort + LOCAL_BLOCK - 1)), host,
                environment.getProperty(PREFIX + "output-ring", Integer.class, 1 << 10),
                environment.getProperty(PREFIX + "leader-heartbeat-timeout-ms", Long.class, 10_000L));
    }

    /// A `LOCAL` member's first port when none is set: a block of [#LOCAL_BLOCK] UDP ports between
    /// [#DEFAULT_LOCAL_BASE_PORT] and 60000 that are all free on this host, searched from a place given by the
    /// process's id, so that two venues on one host (tests run
    /// several) do not meet. The member and its gateway are in one process, so they agree on it.
    ///
    /// @return the block's first port
    static int freeLocalBlock() {
        // Each process starts its search at a place of its own, so that venues starting together on one host (tests
        // in several forks) seldom try the same block at the same moment.
        int blocks = (60_000 - DEFAULT_LOCAL_BASE_PORT) / LOCAL_BLOCK;
        int first = (int) (ProcessHandle.current().pid() % blocks);
        for (int i = 0; i < blocks; i++) {
            int base = DEFAULT_LOCAL_BASE_PORT + LOCAL_BLOCK * ((first + i) % blocks);
            if (free(base)) {
                return base;
            }
        }
        throw new IllegalStateException("No free block of UDP ports for RFQ's one-member cluster: set "
                + PREFIX + "base-port");
    }

    private static boolean free(final int base) {
        List<DatagramSocket> held = new ArrayList<>();
        try {
            for (int port = base; port < base + LOCAL_BLOCK; port++) {
                held.add(new DatagramSocket(port));
            }
            return true;
        } catch (final SocketException e) {
            return false;
        } finally {
            held.forEach(DatagramSocket::close);
        }
    }

    /// The members' ingress endpoints, as a cluster client names them (`id=host:port,...`).
    ///
    /// @return the endpoints
    public String ingressEndpoints() {
        StringBuilder endpoints = new StringBuilder();
        for (int id = 0; id < hosts.size(); id++) {
            if (id > 0) {
                endpoints.append(',');
            }
            endpoints.append(id).append('=').append(hosts.get(id)).append(':').append(basePort + 10 * id + 1);
        }
        return endpoints.toString();
    }
}
