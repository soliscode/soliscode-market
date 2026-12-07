/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.io.File;
import java.io.IOException;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import org.agrona.CloseHelper;
import org.jspecify.annotations.Nullable;

import io.aeron.Aeron;
import io.aeron.archive.client.AeronArchive;
import io.aeron.cluster.service.Cluster;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;

/// The spike's cluster: `members` matching cluster members in this JVM, each with its own media
/// driver, archive, consensus module and service, talking over UDP on the loopback interface, and a
/// separate media driver for the clients (session side) and output consumers.
///
/// In-process members share the JVM's heap and GC, which a production deployment does not; they
/// share nothing else (each has its own driver, directories and ports).
public final class SpikeCluster implements AutoCloseable {

    static final int OUTPUT_STREAM_ID = ClusterProtocol.OUTPUT_STREAM_ID;
    private static final String HOST = "localhost";

    private final int memberCount;
    private final MatchingVenue.Factory venue;
    private final String idle;
    private final long heartbeatTimeoutMs;
    private final int ringCapacity;
    private final int basePort;
    private final int outputPort;
    private final MatchingClusterMember.Spec[] specs;
    private final @Nullable MatchingClusterMember[] members;
    /// T-0533: the term length of the members' output recordings; a test of a stalled recorder
    /// makes it small before it restarts a member.
    private final int recordingTermLength;
    /// T-0524: each member's output retention, 0 for ever; set before the members start.
    private long outputRetentionNanos;
    /// T-0533: the term length of the cluster's log; a test of pruning makes it small, and the
    /// archive's segment files with it.
    private final int logTermLength;
    /// T-0533: whether the members have a factory for the second venue that fills a gap.
    private final boolean secondVenue;
    private final MediaDriver clientDriver;
    private final Aeron clientAeron;

    /// Starts a fresh cluster.
    ///
    /// @param dirArg the directory for every member's files
    /// @param memberCountArg how many members (3)
    /// @param venueArg the members' venue
    /// @param idleArg the idle strategy (`busy`, `yield`, `backoff`)
    /// @param heartbeatTimeoutMsArg the leader heartbeat timeout
    /// @param ringCapacityArg each member's output replay ring
    public SpikeCluster(final Path dirArg, final int memberCountArg, final MatchingVenue.Factory venueArg,
            final String idleArg, final long heartbeatTimeoutMsArg, final int ringCapacityArg) {
        this(dirArg, memberCountArg, venueArg, idleArg, heartbeatTimeoutMsArg, ringCapacityArg,
                OutputRecording.TERM_LENGTH);
    }

    /// Starts a fresh cluster whose members' output recordings have a given term length (T-0533).
    ///
    /// @param dirArg the directory for every member's files
    /// @param memberCountArg how many members (3)
    /// @param venueArg the members' venue
    /// @param idleArg the idle strategy (`busy`, `yield`, `backoff`)
    /// @param heartbeatTimeoutMsArg the leader heartbeat timeout
    /// @param ringCapacityArg each member's output replay ring
    /// @param recordingTermLengthArg the term length of each member's output recording
    public SpikeCluster(final Path dirArg, final int memberCountArg, final MatchingVenue.Factory venueArg,
            final String idleArg, final long heartbeatTimeoutMsArg, final int ringCapacityArg,
            final int recordingTermLengthArg) {
        this(dirArg, memberCountArg, venueArg, idleArg, heartbeatTimeoutMsArg, ringCapacityArg,
                recordingTermLengthArg, MatchingClusterMember.Recording.LOG_TERM_LENGTH);
    }

    /// Starts a fresh cluster with a given term length of its log too (T-0533), which is then also
    /// the length of the archive's segment files.
    ///
    /// @param dirArg the directory for every member's files
    /// @param memberCountArg how many members (3)
    /// @param venueArg the members' venue
    /// @param idleArg the idle strategy (`busy`, `yield`, `backoff`)
    /// @param heartbeatTimeoutMsArg the leader heartbeat timeout
    /// @param ringCapacityArg each member's output replay ring
    /// @param recordingTermLengthArg the term length of each member's output recording
    /// @param logTermLengthArg the term length of the cluster's log
    public SpikeCluster(final Path dirArg, final int memberCountArg, final MatchingVenue.Factory venueArg,
            final String idleArg, final long heartbeatTimeoutMsArg, final int ringCapacityArg,
            final int recordingTermLengthArg, final int logTermLengthArg) {
        this(dirArg, memberCountArg, venueArg, idleArg, heartbeatTimeoutMsArg, ringCapacityArg,
                recordingTermLengthArg, logTermLengthArg, true);
    }

    /// Starts a fresh cluster whose members may have no second venue to fill a gap with (T-0533).
    ///
    /// @param dirArg the directory for every member's files
    /// @param memberCountArg how many members (3)
    /// @param venueArg the members' venue
    /// @param idleArg the idle strategy (`busy`, `yield`, `backoff`)
    /// @param heartbeatTimeoutMsArg the leader heartbeat timeout
    /// @param ringCapacityArg each member's output replay ring
    /// @param recordingTermLengthArg the term length of each member's output recording
    /// @param logTermLengthArg the term length of the cluster's log
    /// @param secondVenueArg whether the members can build a second venue
    public SpikeCluster(final Path dirArg, final int memberCountArg, final MatchingVenue.Factory venueArg,
            final String idleArg, final long heartbeatTimeoutMsArg, final int ringCapacityArg,
            final int recordingTermLengthArg, final int logTermLengthArg, final boolean secondVenueArg) {
        this.recordingTermLength = recordingTermLengthArg;
        this.logTermLength = logTermLengthArg;
        this.secondVenue = secondVenueArg;
        this.memberCount = memberCountArg;
        this.venue = venueArg;
        this.idle = idleArg;
        this.heartbeatTimeoutMs = heartbeatTimeoutMsArg;
        this.ringCapacity = ringCapacityArg;
        this.basePort = freePortBlock(10 * memberCountArg + 10);
        this.outputPort = basePort + 10 * memberCountArg + 1;
        List<String> hosts = new ArrayList<>();
        for (int i = 0; i < memberCountArg; i++) {
            hosts.add(HOST);
        }
        this.specs = new MatchingClusterMember.Spec[memberCountArg];
        this.members = new MatchingClusterMember[memberCountArg];
        for (int i = 0; i < memberCountArg; i++) {
            specs[i] = new MatchingClusterMember.Spec(i, List.copyOf(hosts), basePort,
                    dirArg.resolve("member-" + i).toFile(), true, idleArg, heartbeatTimeoutMsArg);
        }
        for (int i = 0; i < memberCountArg; i++) {
            launch(i, specs[i]);
        }
        this.clientDriver = MediaDriver.launch(new MediaDriver.Context()
                .aeronDirectoryName(new File(dirArg.toFile(), "client-driver").getAbsolutePath())
                .threadingMode(ThreadingMode.SHARED)
                .dirDeleteOnStart(true)
                .dirDeleteOnShutdown(true));
        this.clientAeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(clientDriver.aeronDirectoryName()));
    }

    /// The output stream's channel at the consumer.
    ///
    /// @return the channel
    String outputChannel() {
        return "aeron:udp?endpoint=" + HOST + ":" + outputPort + "|so-rcvbuf=2m|rcv-wnd=2m";
    }

    /// The members' ingress endpoints.
    ///
    /// @return the endpoints
    public String ingressEndpoints() {
        return specs[0].ingressEndpoints();
    }

    /// The client media driver's directory.
    ///
    /// @return the directory
    public String clientAeronDirectory() {
        return clientDriver.aeronDirectoryName();
    }

    /// The consumers' Aeron client.
    ///
    /// @return the client
    Aeron clientAeron() {
        return clientAeron;
    }

    /// A member, if running.
    ///
    /// @param index the member
    /// @return the member, or `null` if stopped
    @Nullable MatchingClusterMember member(final int index) {
        return members[index];
    }

    /// A running member's service.
    ///
    /// @param index the member
    /// @return its service
    public MatchingClusteredService service(final int index) {
        MatchingClusterMember member = members[index];
        if (member == null) {
            throw new IllegalStateException("member " + index + " is stopped");
        }
        return member.service();
    }

    /// The running members.
    ///
    /// @return their indexes
    List<Integer> running() {
        List<Integer> running = new ArrayList<>();
        for (int i = 0; i < memberCount; i++) {
            if (members[i] != null) {
                running.add(i);
            }
        }
        return running;
    }

    /// Waits for a leader among the running members.
    ///
    /// @param timeout how long to wait
    /// @return the leader's index
    public int awaitLeader(final Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            for (final int i : running()) {
                if (service(i).role() == Cluster.Role.LEADER) {
                    return i;
                }
            }
            pause(10);
        }
        throw new IllegalStateException("no leader within " + timeout);
    }

    /// Stops a member at once (its service, consensus module, archive and driver).
    ///
    /// @param index the member
    public void stop(final int index) {
        MatchingClusterMember member = members[index];
        members[index] = null;
        CloseHelper.quietClose(member);
    }

    /// Starts a stopped member again with its log and snapshots.
    ///
    /// @param index the member
    public void restart(final int index) {
        launch(index, specs[index].restart());
    }

    /// A new client for a producer.
    ///
    /// @param producerId the producer
    /// @param listener receives acks
    /// @return the client
    public ClusterCommandClient client(final int producerId, final ClusterCommandClient.AckListener listener) {
        return ClusterCommandClient.connect(clientAeronDirectory(), ingressEndpoints(),
                "aeron:udp?endpoint=" + HOST + ":0", producerId, 1 << 16,
                Duration.ofMillis(Math.max(500, heartbeatTimeoutMs)).toNanos(), listener);
    }

    /// T-0533: a client of a member's archive, on the consumers' media driver, for a reader of the
    /// member's output recording.
    ///
    /// @param index the member
    /// @return the client; the caller closes it
    public AeronArchive archive(final int index) {
        return AeronArchive.connect(new AeronArchive.Context()
                .aeron(clientAeron)
                .ownsAeronClient(false)
                .controlRequestChannel("aeron:udp?endpoint=" + HOST + ":" + (basePort + 10 * index + 5))
                .controlResponseChannel("aeron:udp?endpoint=" + HOST + ":0"));
    }

    /// T-0533: a channel on which a member's archive replays to a reader on the consumers' driver.
    ///
    /// @param index the member
    /// @return the channel
    public String replayChannel(final int index) {
        return "aeron:udp?endpoint=" + HOST + ":" + (outputPort + 1 + index);
    }

    /// T-0533: the directory of a member's media driver, for a subscriber of its local streams.
    ///
    /// @param index the member
    /// @return the directory
    String memberAeronDirectory(final int index) {
        return specs[index].aeronDirectory();
    }

    /// Waits for a condition, polling the given work in between.
    ///
    /// @param condition the condition
    /// @param timeout how long to wait
    /// @param work polled while waiting (clients, readers)
    /// @param what what is awaited, for the failure message
    public static void await(final BooleanSupplier condition, final Duration timeout, final Runnable work,
            final String what) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException("timed out waiting for " + what);
            }
            work.run();
            Thread.onSpinWait();
        }
    }

    /// T-0539: where the shard's members are, for a reader that finds them by the port layout.
    ///
    /// @return the cluster's base port; every member's host is the loopback host
    public int basePort() {
        return basePort;
    }

    /// T-0539: a port of the cluster's block that no member and no test reader uses.
    ///
    /// @param n which one, 0 to 3
    /// @return the port
    public int sparePort(final int n) {
        return outputPort + 5 + n;
    }

    /// The loopback host that every member uses.
    ///
    /// @return the host
    public static String host() {
        return HOST;
    }

    @Override
    public void close() {
        CloseHelper.quietClose(clientAeron);
        for (int i = 0; i < memberCount; i++) {
            stop(i);
        }
        CloseHelper.quietClose(clientDriver);
    }

    /// T-0524: whether every running member has removed the front of its output recording at least once.
    ///
    /// @return whether each has
    public boolean everyMemberTrimmed() {
        for (final int index : running()) {
            MatchingClusterMember member = member(index);
            if (member == null || member.recorder().outputTrims() == 0L) {
                return false;
            }
        }
        return true;
    }

    /// T-0524: asks each running member to apply its output retention at its recorder's next turn, without waiting.
    public void askTrim() {
        for (final int index : running()) {
            MatchingClusterMember member = member(index);
            if (member != null) {
                member.recorder().trimNow();
            }
        }
    }

    /// T-0524: sets each member's output retention, for the members started after.
    ///
    /// @param nanos how long a member keeps its output recording's segment files; 0 for ever
    void outputRetention(final long nanos) {
        this.outputRetentionNanos = nanos;
    }

    private void launch(final int index, final MatchingClusterMember.Spec spec) {
        MatchingClusteredService service = new MatchingClusteredService(venue, outputChannel(), OUTPUT_STREAM_ID,
                ringCapacity);
        if (venue instanceof SpikeVenue spike) {
            service.shard(spike.shard()); // T-0524: each record carries its shard, as a member's does
        }
        // T-0533: the same factory builds the second venue that fills a gap in the output recording.
        members[index] = MatchingClusterMember.launch(spec, service,
                new MatchingClusterMember.Recording(secondVenue ? venue : null, 0L, recordingTermLength,
                        logTermLength, outputRetentionNanos));
    }

    private static int freePortBlock(final int size) {
        for (int attempt = 0; attempt < 50; attempt++) {
            int base = 20_000 + 50 * ThreadLocalRandom.current().nextInt(400);
            if (free(base, size)) {
                return base;
            }
        }
        throw new IllegalStateException("no free block of " + size + " UDP ports");
    }

    private static boolean free(final int base, final int size) {
        for (int port = base; port < base + size; port++) {
            try (DatagramSocket socket = new DatagramSocket(port, InetAddress.getLoopbackAddress())) {
                socket.setReuseAddress(false);
            } catch (final IOException e) {
                return false;
            }
        }
        return true;
    }

    static void pause(final long millis) {
        LockSupport.parkNanos(Duration.ofMillis(millis).toNanos());
    }

    /// The spike's base directory under `target`.
    ///
    /// @param name the test's name
    /// @return the directory
    public static Path workDir(final String name) {
        return Path.of("target", "cluster-spike", name).toAbsolutePath();
    }

    String idle() {
        return idle;
    }
}
