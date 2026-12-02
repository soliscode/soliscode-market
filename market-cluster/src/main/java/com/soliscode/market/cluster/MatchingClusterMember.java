/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.io.File;
import java.util.List;
import java.util.StringJoiner;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.agrona.ErrorHandler;
import org.agrona.concurrent.BackoffIdleStrategy;
import org.agrona.concurrent.BusySpinIdleStrategy;
import org.agrona.concurrent.IdleStrategy;
import org.agrona.concurrent.NoOpLock;
import org.agrona.concurrent.YieldingIdleStrategy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.aeron.archive.Archive;
import io.aeron.archive.ArchiveThreadingMode;
import io.aeron.archive.client.AeronArchive;
import io.aeron.cluster.ClusteredMediaDriver;
import io.aeron.cluster.ConsensusModule;
import io.aeron.cluster.ElectionState;
import io.aeron.cluster.NanosecondClusterClock;
import io.aeron.cluster.service.ClusteredServiceContainer;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;

/// ADR 041 — one member of a shard's matching cluster: a [ClusteredMediaDriver] (media driver,
/// archive, consensus module) and a [ClusteredServiceContainer] running the
/// [MatchingClusteredService].
///
/// Ports, per member `i` on its host, from `basePort + 10 * i`: +1 ingress, +2 consensus, +3 log,
/// +4 catch-up, +5 archive control. A fixed membership (ADR 041): the members are configured, and a
/// member that restarts with the same id catches up from its snapshot and the log.
///
/// Thread safety: [#close] may be called from any thread once.
public final class MatchingClusterMember implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(MatchingClusterMember.class);

    private final ClusteredMediaDriver driver;
    private final ClusteredServiceContainer container;
    private final MatchingClusteredService service;
    private final Spec spec;

    /// How a member runs.
    ///
    /// @param memberId this member's id, 0..hosts-1
    /// @param hosts the host of each member, by id
    /// @param basePort the first port of the cluster's block
    /// @param baseDir this member's directory (driver, archive, cluster)
    /// @param fresh whether to delete the member's previous log, archive and snapshots
    /// @param idle the idle strategy of the driver, archive, consensus module and service:
    ///        `busy`, `yield` or `backoff`
    /// @param leaderHeartbeatTimeoutMs how long followers wait for the leader before electing
    ///        another (Aeron's default is 10 s); the main term of the failover time
    public record Spec(int memberId, List<String> hosts, int basePort, File baseDir, boolean fresh, String idle,
            long leaderHeartbeatTimeoutMs) {

        /// The same member, restarted: same id, ports and directory, keeping its log and snapshots.
        ///
        /// @return the spec
        public Spec restart() {
            return new Spec(memberId, hosts, basePort, baseDir, false, idle, leaderHeartbeatTimeoutMs);
        }

        /// The members, as the consensus module takes them.
        ///
        /// @return `id,ingress,consensus,log,catchup,archive|...`
        public String clusterMembers() {
            StringJoiner members = new StringJoiner("|");
            for (int id = 0; id < hosts.size(); id++) {
                String host = hosts.get(id);
                int port = basePort + 10 * id;
                members.add(id + "," + host + ":" + (port + 1) + "," + host + ":" + (port + 2) + "," + host + ":"
                        + (port + 3) + "," + host + ":" + (port + 4) + "," + host + ":" + (port + 5));
            }
            return members.toString();
        }

        /// The ingress endpoints, as a client takes them.
        ///
        /// @return `id=host:port,...`
        public String ingressEndpoints() {
            return ingressEndpoints(hosts, basePort);
        }

        /// The ingress endpoints of a cluster.
        ///
        /// @param hosts the host of each member
        /// @param basePort the cluster's base port
        /// @return `id=host:port,...`
        public static String ingressEndpoints(final List<String> hosts, final int basePort) {
            StringJoiner endpoints = new StringJoiner(",");
            for (int id = 0; id < hosts.size(); id++) {
                endpoints.add(id + "=" + hosts.get(id) + ":" + (basePort + 10 * id + 1));
            }
            return endpoints.toString();
        }

        /// The aeron directory of this member's media driver.
        ///
        /// @return the directory
        public String aeronDirectory() {
            return new File(baseDir, "driver").getAbsolutePath();
        }

        private String host() {
            return hosts.get(memberId);
        }

        private int archivePort() {
            return basePort + 10 * memberId + 5;
        }

        private Supplier<IdleStrategy> idleStrategy() {
            return switch (idle) {
                case "busy" -> BusySpinIdleStrategy::new;
                case "yield" -> YieldingIdleStrategy::new;
                default -> () -> new BackoffIdleStrategy(1, 10, 1_000, 100_000);
            };
        }
    }

    private MatchingClusterMember(final Spec specArg, final ClusteredMediaDriver driverArg,
            final ClusteredServiceContainer containerArg, final MatchingClusteredService serviceArg) {
        this.spec = specArg;
        this.driver = driverArg;
        this.container = containerArg;
        this.service = serviceArg;
    }

    /// Starts a member.
    ///
    /// @param spec how it runs
    /// @param service its service
    /// @return the running member
    public static MatchingClusterMember launch(final Spec spec, final MatchingClusteredService service) {
        // T-0511: directories of another release are refused before Aeron reads one entry of them.
        ClusterDirectoryFormat.check(spec.baseDir(), spec.fresh());
        String aeronDir = spec.aeronDirectory();
        ErrorHandler errors = e -> LOG.warn("Cluster member {}: {}", spec.memberId(), e.toString(), e);
        Supplier<IdleStrategy> idle = spec.idleStrategy();
        MediaDriver.Context driverContext = new MediaDriver.Context()
                .aeronDirectoryName(aeronDir)
                .threadingMode(ThreadingMode.SHARED)
                .sharedIdleStrategy(idle.get())
                .termBufferSparseFile(true)
                .dirDeleteOnStart(true)
                .dirDeleteOnShutdown(true)
                .errorHandler(errors);
        String localControl = "aeron:ipc?term-length=64k";
        Archive.Context archiveContext = new Archive.Context()
                .aeronDirectoryName(aeronDir)
                .archiveDir(new File(spec.baseDir(), "archive"))
                .archiveId(spec.memberId())
                .controlChannel("aeron:udp?endpoint=" + spec.host() + ":" + spec.archivePort())
                .localControlChannel(localControl)
                .replicationChannel("aeron:udp?endpoint=" + spec.host() + ":0")
                .recordingEventsEnabled(false)
                .threadingMode(ArchiveThreadingMode.SHARED)
                .idleStrategySupplier(idle)
                .deleteArchiveOnStart(spec.fresh())
                .errorHandler(errors);
        AeronArchive.Context archiveClient = new AeronArchive.Context()
                .lock(NoOpLock.INSTANCE)
                .controlRequestChannel(localControl)
                .controlRequestStreamId(archiveContext.localControlStreamId())
                .controlResponseChannel(localControl)
                .aeronDirectoryName(aeronDir);
        File clusterDir = new File(spec.baseDir(), "cluster");
        ConsensusModule.Context consensusContext = new ConsensusModule.Context()
                .clusterMemberId(spec.memberId())
                .clusterMembers(spec.clusterMembers())
                .clusterDir(clusterDir)
                .ingressChannel("aeron:udp?term-length=64k")
                .logChannel("aeron:udp?term-length=64m")
                .replicationChannel("aeron:udp?endpoint=" + spec.host() + ":0")
                .archiveContext(archiveClient.clone())
                .authenticatorSupplier(ClusterFormatAuthenticator::new)
                .clusterClock(new NanosecondClusterClock())
                .leaderHeartbeatTimeoutNs(TimeUnit.MILLISECONDS.toNanos(spec.leaderHeartbeatTimeoutMs()))
                .leaderHeartbeatIntervalNs(TimeUnit.MILLISECONDS.toNanos(
                        Math.max(10L, spec.leaderHeartbeatTimeoutMs() / 10)))
                .idleStrategySupplier(idle)
                .deleteDirOnStart(spec.fresh())
                .aeronDirectoryName(aeronDir)
                .errorHandler(errors);
        ClusteredMediaDriver driver = ClusteredMediaDriver.launch(driverContext, archiveContext, consensusContext);
        ClusteredServiceContainer.Context containerContext = new ClusteredServiceContainer.Context()
                .aeronDirectoryName(aeronDir)
                .archiveContext(archiveClient.clone())
                .clusterDir(clusterDir)
                .clusteredService(service)
                .idleStrategySupplier(idle)
                .errorHandler(errors);
        ClusteredServiceContainer container = ClusteredServiceContainer.launch(containerContext);
        LOG.info("Matching cluster member {} launched ({} members, base port {})", spec.memberId(),
                spec.hosts().size(), spec.basePort());
        return new MatchingClusterMember(spec, driver, container, service);
    }

    /// This member's service.
    ///
    /// @return the service
    public MatchingClusteredService service() {
        return service;
    }

    /// How this member runs.
    ///
    /// @return the spec
    public Spec spec() {
        return spec;
    }

    /// Whether this member has joined the cluster: its consensus module is active and its last
    /// election has closed, which for a restarted member means it has caught up with the leader's
    /// log. A rolling restart waits for this before it stops the next member.
    ///
    /// @return whether joined
    public boolean isJoined() {
        ConsensusModule.Context context = consensusModule();
        return ConsensusModule.State.get(context.moduleStateCounter().get()) == ConsensusModule.State.ACTIVE
                && ElectionState.get(context.electionStateCounter().get()) == ElectionState.CLOSED;
    }

    /// The consensus module's context, for its counters (role, commit position, snapshots).
    ///
    /// @return the context
    public ConsensusModule.Context consensusModule() {
        return driver.consensusModule().context();
    }

    /// Stops the member: the service container, then the consensus module, archive and driver.
    @Override
    public void close() {
        container.close();
        driver.close();
    }
}
