/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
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
import org.jspecify.annotations.Nullable;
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
/// Thread safety: [#close] may be called from any thread, and more than once.
public final class MatchingClusterMember implements AutoCloseable {

    /// What a member's `role` file says once the member has stopped itself (T-0533).
    public static final String STOPPED_ROLE = "STOPPED";

    private static final Logger LOG = LoggerFactory.getLogger(MatchingClusterMember.class);

    private final ClusteredMediaDriver driver;
    private final ClusteredServiceContainer container;
    private final MatchingClusteredService service;
    private final Spec spec;
    private final OutputRecorder recorder;
    private boolean closed;
    private volatile @Nullable String stoppedBecause;

    /// T-0533: how a member records its output.
    ///
    /// @param replicaFactory builds the second venue that fills a gap in the recording, as the
    ///        member's own venue was built and sharing nothing with it; `null` if there is none (a
    ///        gap is then not filled, and the recorder reports it)
    /// @param pruneIntervalNanos how often the member prunes its log, never past the snapshot that
    ///        the recording needs; 0 for never
    /// @param termLength the term length of the recording's stream ([OutputRecording#TERM_LENGTH]);
    ///        half of it is how far the service can be ahead of the archive before an offer fails
    /// @param logTermLength the term length of the cluster's log ([#LOG_TERM_LENGTH]). A smaller one
    ///        is also the length of the archive's segment files, so that a test can prune a short log
    /// @param outputRetentionNanos T-0524 (ADR 063, section 5): how long the output recording is kept; 0 for ever
    public record Recording(MatchingVenue.@Nullable Factory replicaFactory, long pruneIntervalNanos,
            int termLength, int logTermLength, long outputRetentionNanos) {

        /// The term length of the cluster's log.
        public static final int LOG_TERM_LENGTH = 64 * 1024 * 1024;

        /// No second venue and no pruning.
        public static final Recording NONE = new Recording(null, 0L, OutputRecording.TERM_LENGTH, LOG_TERM_LENGTH, 0L);

        /// A recording with the stream's usual term length.
        ///
        /// @param factory builds the second venue, or `null`
        /// @param pruneNanos how often the member prunes its log; 0 for never
        /// @return the settings
        public static Recording of(final MatchingVenue.@Nullable Factory factory, final long pruneNanos) {
            return of(factory, pruneNanos, 0L);
        }

        /// T-0524: a recording with the stream's usual term length and a retention of the output.
        ///
        /// @param factory builds the second venue, or `null`
        /// @param pruneNanos how often the member prunes its log; 0 for never
        /// @param retentionNanos how long the output recording is kept; 0 for ever
        /// @return the settings
        public static Recording of(final MatchingVenue.@Nullable Factory factory, final long pruneNanos,
                final long retentionNanos) {
            return new Recording(factory, pruneNanos, OutputRecording.TERM_LENGTH, LOG_TERM_LENGTH, retentionNanos);
        }
    }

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
            final ClusteredServiceContainer containerArg, final MatchingClusteredService serviceArg,
            final AeronArchive.Context archiveClient, final Recording recording) {
        this.spec = specArg;
        this.driver = driverArg;
        this.container = containerArg;
        this.service = serviceArg;
        this.recorder = new OutputRecorder(new OutputRecorder.Settings(specArg.memberId(), specArg.aeronDirectory(),
                archiveClient, new File(specArg.baseDir(), "cluster"), new File(specArg.baseDir(), "archive"),
                recording.replicaFactory(), recording.pruneIntervalNanos(), recording.outputRetentionNanos(),
                recording.termLength(), this::stopRefused),
                serviceArg);
    }

    /// Starts a member whose output recording has no second venue to fill a gap with, and whose log
    /// is not pruned.
    ///
    /// @param spec how it runs
    /// @param service its service
    /// @return the running member
    public static MatchingClusterMember launch(final Spec spec, final MatchingClusteredService service) {
        return launch(spec, service, Recording.NONE);
    }

    /// Starts a member.
    ///
    /// @param spec how it runs
    /// @param service its service
    /// @param recording how it records its output (T-0533)
    /// @return the running member
    public static MatchingClusterMember launch(final Spec spec, final MatchingClusteredService service,
            final Recording recording) {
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
        if (recording.logTermLength() < Recording.LOG_TERM_LENGTH) {
            archiveContext.segmentFileLength(Math.max(recording.logTermLength(), recording.termLength()));
        }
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
                .logChannel("aeron:udp?term-length=" + recording.logTermLength())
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
        MatchingClusterMember member = new MatchingClusterMember(spec, driver, container, service,
                archiveClient.clone(), recording);
        member.recorder.start();
        return member;
    }

    /// T-0533: the member's output recording is refused: this shard's member is closed, on a thread
    /// of its own (the recorder's thread, which calls this, is one of the things that close stops).
    /// The process goes on: it can hold a member of other shards.
    private void stopRefused(final String reason) {
        stoppedBecause = reason;
        Thread closer = new Thread(() -> {
            close();
            recordStopped();
        }, "cluster-member-" + spec.memberId() + "-stop");
        closer.setDaemon(true);
        closer.start();
    }

    /// The member's `role` file, which the orchestrator and operators read to find the leader, says
    /// `STOPPED` once a refused member is closed: the process is still up, and the file would
    /// otherwise go on saying what the member was, `LEADER` perhaps.
    private void recordStopped() {
        Path file = MatchingClusteredService.roleFile(new File(spec.baseDir(), "cluster"));
        try {
            Path temporary = file.resolveSibling("role.tmp");
            Files.writeString(temporary, STOPPED_ROLE);
            Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (final IOException e) {
            LOG.warn("Cluster member {}: could not record that it stopped in {}: {}", spec.memberId(), file,
                    e.toString());
        }
    }

    /// T-0533: the member's recorder: the state of its output recording.
    ///
    /// @return the recorder
    public OutputRecorder recorder() {
        return recorder;
    }

    /// T-0533: why the member stopped itself.
    ///
    /// @return the reason, or `null` if it has not
    public @Nullable String stoppedBecause() {
        return stoppedBecause;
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
    public synchronized void close() {
        // Synchronized: a second caller returns only when the member is closed.
        if (!closed) {
            closed = true;
            recorder.close();
            container.close();
            driver.close();
        }
    }
}
