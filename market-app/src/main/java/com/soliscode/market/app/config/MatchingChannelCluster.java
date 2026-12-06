/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.Transport;
import com.soliscode.market.cluster.ClusterCommandClient;
import com.soliscode.market.cluster.ClusterProtocol;
import com.soliscode.market.cluster.ClusterSessionTransport;
import com.soliscode.market.cluster.ShardFreshness;
import com.soliscode.market.cluster.ShardedClusterTransport;

import io.aeron.Aeron;
import io.aeron.driver.MediaDriver;

/// ADR 041 (T-0092) — the session side of the matching channel's `CLUSTER` mode
/// (`market.transport.matching-channel.type=CLUSTER`): the session and admin processes send their
/// commands to a shard's matching cluster and read its events from the cluster's output stream,
/// through a [ClusterSessionTransport]. The settings, under
/// `market.transport.matching-channel.cluster`:
///
/// | Key | Default | |
/// |-----|---------|---|
/// | `ingress-endpoints` | (required) | the members' ingress endpoints, `id=host:port,...` |
/// | `output-channel` | (required) | this process's endpoint of the output stream |
/// | `output-stream-id` | 4100 | the output stream's id |
/// | `egress-channel` | `aeron:udp?endpoint=localhost:0` | where the leader acknowledges this process |
/// | `producer-id` | (required) | this producer: the session process (with its cold spare), the admin process |
/// | `resend-after-ms` | 2000 | how long a request waits for its acknowledgement before the outbox is sent again |
/// | `directory` | the embedded driver's | the media driver to connect to |
/// | `shards` | 1 | how many shards (matching clusters) the venue has |
/// | `shard-<n>.ingress-endpoints`, `shard-<n>.output-channel` | (n ≥ 1) | shard `n`'s (shard 0's: above) |
///
/// T-0543 (ADR 056, section 1): there is no `epoch` setting any more, and a process that is given
/// one does not start. Each shard gives a producer its epoch, and a producer that is fenced stops
/// its process ([AeronClientTerminationGuard#stopFenced]). Each shard's client has an answer
/// stream of its own (`ClusterSessionTransport.EGRESS_STREAM` plus the shard's index). A gateway
/// (the `session-active` profile) sends a shard an alive entry when it has sent it nothing for
/// `market.session.alive-interval` (10 seconds), and stops when a shard's log is restored under it.
///
/// With more than one shard, commands go to the shard of their instrument (the instrument's
/// `shard` setting) through a [ShardedClusterTransport], which the migration agent can move an
/// instrument on. The orchestrator's `ManifestHostResolver` sets them for each role of a cluster
/// deployment.
public final class MatchingChannelCluster implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(MatchingChannelCluster.class);
    private static final String PREFIX = "market.transport.matching-channel.cluster.";
    /// T-0522 (ADR 057, section 1): the highest producer id, the admin process's.
    private static final int MAX_PRODUCER_ID = 4095;
    private static final String SESSION_PROFILE = "session-active";
    /// T-0543: how long a gateway sends a shard nothing before it sends it an alive entry.
    private static final String ALIVE_INTERVAL = "market.session.alive-interval";
    /// T-0513: the most events of a shard's output that a gateway keeps while it reads its state back.
    private static final String KEPT_RECORDS = "market.session.read-back.kept-records";
    private static final long DEFAULT_KEPT_RECORDS = 1_000_000L;

    private final VenueAeronClient client;
    private final Transport<MatchingCommand, MatchingEvent> transport;
    private final @Nullable ShardedClusterTransport sharded;
    private final Settings settings;
    private final List<ClusterSessionTransport> shardTransports;

    private MatchingChannelCluster(final VenueAeronClient clientArg,
            final Transport<MatchingCommand, MatchingEvent> transportArg,
            final @Nullable ShardedClusterTransport shardedArg, final Settings settingsArg,
            final ClusterSessionTransport[] shardTransportsArg) {
        this.client = clientArg;
        this.transport = transportArg;
        this.sharded = shardedArg;
        this.settings = settingsArg;
        this.shardTransports = List.of(shardTransportsArg);
    }

    /// Reads the settings, connects the Aeron client and connects to the cluster. Blocks until a
    /// leader accepts the session.
    ///
    /// @param environment the venue's configuration
    /// @param mediaDriver the process's embedded media driver, if it has one
    /// @param guard stops the process in an orderly way if the client terminates, if available
    /// @param clientName the client's name in logs
    /// @param route the shard of each instrument, by instrument id (used with more than one shard)
    /// @return the connected channel
    static MatchingChannelCluster connect(final Environment environment, final @Nullable MediaDriver mediaDriver,
            final @Nullable AeronClientTerminationGuard guard, final String clientName, final int[] route) {
        Settings settings = Settings.of(environment);
        VenueAeronClient client = VenueAeronClient.connect(environment.getProperty(PREFIX + "directory", ""),
                mediaDriver, guard, clientName, PREFIX + "directory");
        ClusterSessionTransport[] transports = connectShards(client, settings, clientName);
        watch(transports, environment, guard, clientName);
        if (transports.length == 1) {
            return new MatchingChannelCluster(client, transports[0], null, settings, transports);
        }
        checkRoute(route, transports.length);
        ShardedClusterTransport venue = new ShardedClusterTransport(transports, route);
        return new MatchingChannelCluster(client, venue, venue, settings, transports);
    }

    /// T-0543 (ADR 056, sections 1 and 2): a fenced producer of any kind stops its process. A gateway
    /// (the `session-active` profile) holds state made from the shards' output, so it also stops when
    /// a shard's log is restored under it, and it says that it is there when it has sent a shard
    /// nothing for `market.session.alive-interval`. T-0513 (section 4): a gateway holds each shard's
    /// output until it has read its state back ([GatewayReadBack]), and stops if, after that, the
    /// leader cannot fill a hole in it.
    ///
    /// @param transports each shard's transport
    /// @param environment the venue's configuration
    /// @param guard stops the process in an orderly way, if available
    /// @param clientName the client's name in logs
    static void watch(final ClusterSessionTransport[] transports, final Environment environment,
            final @Nullable AeronClientTerminationGuard guard, final String clientName) {
        boolean gateway = environment.acceptsProfiles(Profiles.of("session-active"));
        long aliveNanos = environment.getProperty(ALIVE_INTERVAL, Duration.class, Duration.ofSeconds(10)).toNanos();
        // T-0584 (ADR 058, section 5): with several gateways, a gateway's copy of the published totals
        // ages by its own entries too: it says it is there at least every quarter of the copy's bound.
        boolean totals = gateway && GatewayCountCheck.gateways(environment) > 1;
        if (totals) {
            aliveNanos = Math.min(aliveNanos, FirmTotalsSettings.maxAge(environment).toNanos() / 4);
        }
        for (int shard = 0; shard < transports.length; shard++) {
            ClusterSessionTransport transport = transports[shard];
            String name = clientName + ", shard " + shard;
            transport.onFenced(reason -> fenced(guard, name, reason));
            if (gateway) {
                transport.stopAtRestore();
                transport.aliveEvery(aliveNanos);
                if (totals) {
                    transport.freshness(new ShardFreshness()); // before the first send
                }
                transport.holdOutput(environment.getProperty(KEPT_RECORDS, Long.class, DEFAULT_KEPT_RECORDS));
                transport.onOutputLost(() -> outputLost(guard, name));
            }
        }
    }

    /// Connects a session to each shard's cluster.
    private static ClusterSessionTransport[] connectShards(final VenueAeronClient client, final Settings settings,
            final String clientName) {
        String directory = client.aeron().context().aeronDirectoryName();
        List<Shard> shards = settings.shards();
        ClusterSessionTransport[] transports = new ClusterSessionTransport[shards.size()];
        for (int i = 0; i < transports.length; i++) {
            Shard shard = shards.get(i);
            LOG.info("Matching channel ({}): CLUSTER shard {} ingress={} output={} producer={} driver={}",
                    clientName, i, shard.ingressEndpoints(), shard.outputChannel(), settings.producerId(), directory);
            transports[i] = ClusterSessionTransport.connect(client.aeron(), directory, shard.ingressEndpoints(),
                    settings.egressChannel(), shard.outputChannel(), settings.outputStreamId(),
                    settings.producerId(), TimeUnit.MILLISECONDS.toNanos(settings.resendAfterMillis()), i);
        }
        return transports;
    }

    /// Checks that every instrument's shard is one of the venue's.
    ///
    /// @param route the shard of each instrument, by instrument id
    /// @param shards the number of shards
    /// @throws IllegalStateException if an instrument is on a shard past the last
    static void checkRoute(final int[] route, final int shards) {
        for (int id = 0; id < route.length; id++) {
            if (route[id] >= shards) {
                throw new IllegalStateException("instrument " + id + " is on shard " + route[id] + "; " + PREFIX
                        + "shards is " + shards);
            }
        }
    }

    /// T-0543: a fenced producer stops its process, with a status of its own. Called on a thread that
    /// polls or sends, under the transport's lock: the exit runs on a thread of its own.
    private static void fenced(final @Nullable AeronClientTerminationGuard guard, final String name,
            final ClusterCommandClient.Fenced reason) {
        if (guard == null) {
            LOG.error("Matching channel ({}): the producer is fenced ({}), and sends nothing more", name, reason);
            return;
        }
        // T-0522 (ADR 057, section 7): 71 for a fence only; a restored log is a stop to read back (72).
        if (reason == ClusterCommandClient.Fenced.LOG_RESTORED) {
            guard.stopToReadBack(name + ": the shard's log was restored under this process");
        } else {
            guard.stopFenced(name + ": another process of this producer has opened a newer epoch");
        }
    }

    /// T-0513 (ADR 056, section 4, step 5): a gateway that has fallen so far behind a shard's output
    /// that the leader no longer holds what it lacks cannot follow the shard any more. It stops, as
    /// one whose shard's log was restored does, and reads its state back at its next start. Called on
    /// the thread that polls the transport: the exit runs on a thread of its own.
    private static void outputLost(final @Nullable AeronClientTerminationGuard guard, final String name) {
        if (guard == null) {
            LOG.error("Matching channel ({}): the leader no longer holds the output that this gateway lacks", name);
            return;
        }
        guard.stopToReadBack(name + ": the leader no longer holds the output that this gateway lacks");
    }

    /// Whether this process's producer is fenced in a shard (T-0543): it then serves nothing more,
    /// and is stopping.
    ///
    /// @return whether fenced
    public boolean fenced() {
        for (final ClusterSessionTransport shard : shardTransports) {
            if (shard.fenced()) {
                return true;
            }
        }
        return false;
    }

    /// The channel's settings (the producer and its epoch).
    ///
    /// @return the settings
    public Settings settings() {
        return settings;
    }

    /// The transport to the cluster, or to every shard's.
    ///
    /// @return the transport
    public Transport<MatchingCommand, MatchingEvent> transport() {
        return transport;
    }

    /// Each shard's transport, by shard index (T-0513: a gateway opens its epoch in each, and holds
    /// each one's output, while it reads its state back).
    ///
    /// @return the transports
    public List<ClusterSessionTransport> shardTransports() {
        return shardTransports;
    }

    /// The process's Aeron client, on which the cluster's streams run (T-0513: a gateway asks a
    /// replica on it).
    ///
    /// @return the Aeron client
    public Aeron aeron() {
        return client.aeron();
    }

    /// The transport to every shard, with more than one: the migration agent moves instruments on it.
    ///
    /// @return the sharded transport, if the venue has more than one shard
    public Optional<ShardedClusterTransport> sharded() {
        return Optional.ofNullable(sharded);
    }

    @Override
    public void close() {
        transport.close();
        client.close();
    }

    /// One shard's endpoints.
    ///
    /// @param ingressEndpoints its members' ingress endpoints
    /// @param outputChannel this process's endpoint of its output stream
    public record Shard(String ingressEndpoints, String outputChannel) {
    }

    /// The cluster channel's settings.
    ///
    /// @param shards each shard's endpoints, by shard id
    /// @param outputStreamId the output stream's id
    /// @param egressChannel where the leader acknowledges
    /// @param producerId this producer
    /// @param resendAfterMillis how long a request waits for its acknowledgement
    public record Settings(List<Shard> shards, int outputStreamId, String egressChannel, int producerId,
            long resendAfterMillis) {

        /// Reads them from the configuration.
        ///
        /// @param environment the venue's configuration
        /// @return the settings
        /// @throws IllegalStateException if a required setting is missing
        static Settings of(final Environment environment) {
            if (environment.containsProperty(PREFIX + "epoch")) {
                // T-0543 (ADR 056, section 1): a process that is given the setting does not start.
                throw new IllegalStateException(PREFIX + "epoch is set, and the setting is removed: each matching "
                        + "shard gives a producer its epoch. Remove the setting.");
            }
            int count = environment.getProperty(PREFIX + "shards", Integer.class, 1);
            List<Shard> shards = new ArrayList<>();
            shards.add(new Shard(required(environment, "ingress-endpoints"), required(environment, "output-channel")));
            for (int i = 1; i < count; i++) {
                shards.add(new Shard(required(environment, "shard-" + i + ".ingress-endpoints"),
                        required(environment, "shard-" + i + ".output-channel")));
            }
            return new Settings(List.copyOf(shards),
                    environment.getProperty(PREFIX + "output-stream-id", Integer.class,
                            ClusterProtocol.OUTPUT_STREAM_ID),
                    environment.getProperty(PREFIX + "egress-channel", "aeron:udp?endpoint=localhost:0"),
                    producerId(environment),
                    environment.getProperty(PREFIX + "resend-after-ms", Long.class, 2_000L));
        }

        /// T-0522 (ADR 057, section 1): the producer id, 0 to 4095 (0: a process that sends no
        /// commands, a market-data process); a session process is a gateway, 1 to 4093 (4095 is the
        /// admin process's, and, T-0588, 4094 the deciding replica's).
        static int producerId(final Environment environment) {
            String text = required(environment, "producer-id").strip();
            int id;
            try {
                id = Integer.parseInt(text);
            } catch (final NumberFormatException e) {
                throw new IllegalStateException(PREFIX + "producer-id must be a number from 0 to "
                        + MAX_PRODUCER_ID + ", not " + text, e);
            }
            boolean gateway = environment.matchesProfiles(SESSION_PROFILE);
            int low = gateway ? 1 : 0;
            int high = gateway ? MAX_PRODUCER_ID - 2 : MAX_PRODUCER_ID;
            if (id < low || id > high) {
                throw new IllegalStateException(PREFIX + "producer-id is " + id + "; it must be from " + low
                        + " to " + high + (gateway ? " in a session process (a gateway's number; "
                        + (MAX_PRODUCER_ID - 1) + " is the deciding replica's, " + MAX_PRODUCER_ID
                        + " the admin process's)" : ""));
            }
            return id;
        }

        private static String required(final Environment environment, final String key) {
            String value = environment.getProperty(PREFIX + key, "");
            if (value.isBlank()) {
                throw new IllegalStateException(
                        "market.transport.matching-channel.type=CLUSTER requires " + PREFIX + key);
            }
            return value;
        }
    }
}
