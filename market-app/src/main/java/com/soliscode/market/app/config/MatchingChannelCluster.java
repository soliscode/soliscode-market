/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;

import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.RealTime;
import com.soliscode.market.api.Transport;
import com.soliscode.market.cluster.ClusterProtocol;
import com.soliscode.market.cluster.ClusterSessionTransport;
import com.soliscode.market.cluster.ShardedClusterTransport;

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
/// | `epoch` | the start time in seconds | this producer's epoch; a replacement starts a higher one |
/// | `resend-after-ms` | 2000 | how long a request waits for its acknowledgement before the outbox is sent again |
/// | `directory` | the embedded driver's | the media driver to connect to |
/// | `shards` | 1 | how many shards (matching clusters) the venue has |
/// | `shard-<n>.ingress-endpoints`, `shard-<n>.output-channel` | (n ≥ 1) | shard `n`'s (shard 0's: above) |
///
/// With more than one shard, commands go to the shard of their instrument (the instrument's
/// `shard` setting) through a [ShardedClusterTransport], which the migration agent can move an
/// instrument on. The orchestrator's `ManifestHostResolver` sets them for each role of a cluster
/// deployment.
public final class MatchingChannelCluster implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(MatchingChannelCluster.class);
    private static final String PREFIX = "market.transport.matching-channel.cluster.";
    /// Epochs from the start time count seconds from here, so that they fit an int until 2094.
    private static final long EPOCH_ORIGIN_SECONDS = Instant.parse("2026-01-01T00:00:00Z").getEpochSecond();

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
        if (transports.length == 1) {
            return new MatchingChannelCluster(client, transports[0], null, settings, transports);
        }
        checkRoute(route, transports.length);
        ShardedClusterTransport venue = new ShardedClusterTransport(transports, route);
        return new MatchingChannelCluster(client, venue, venue, settings, transports);
    }

    /// Connects a session to each shard's cluster.
    private static ClusterSessionTransport[] connectShards(final VenueAeronClient client, final Settings settings,
            final String clientName) {
        String directory = client.aeron().context().aeronDirectoryName();
        List<Shard> shards = settings.shards();
        ClusterSessionTransport[] transports = new ClusterSessionTransport[shards.size()];
        for (int i = 0; i < transports.length; i++) {
            Shard shard = shards.get(i);
            LOG.info("Matching channel ({}): CLUSTER shard {} ingress={} output={} producer={} epoch={} driver={}",
                    clientName, i, shard.ingressEndpoints(), shard.outputChannel(), settings.producerId(),
                    settings.epoch(), directory);
            transports[i] = ClusterSessionTransport.connect(client.aeron(), directory, shard.ingressEndpoints(),
                    settings.egressChannel(), shard.outputChannel(), settings.outputStreamId(),
                    settings.producerId(), settings.epoch(),
                    TimeUnit.MILLISECONDS.toNanos(settings.resendAfterMillis()), i);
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

    /// T-0269: a producer epoch for now: seconds since the epochs' origin.
    ///
    /// @return the epoch
    public static int epochNow() {
        return (int) (RealTime.millis() / 1_000L - EPOCH_ORIGIN_SECONDS);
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

    /// Each shard's transport, by shard index (T-0269: a session spare fences each before it takes
    /// over).
    ///
    /// @return the transports
    public List<ClusterSessionTransport> shardTransports() {
        return shardTransports;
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
    /// @param epoch its epoch
    /// @param resendAfterMillis how long a request waits for its acknowledgement
    public record Settings(List<Shard> shards, int outputStreamId, String egressChannel, int producerId, int epoch,
            long resendAfterMillis) {

        /// Reads them from the configuration.
        ///
        /// @param environment the venue's configuration
        /// @return the settings
        /// @throws IllegalStateException if a required setting is missing
        static Settings of(final Environment environment) {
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
                    Integer.parseInt(required(environment, "producer-id")),
                    environment.getProperty(PREFIX + "epoch", Integer.class,
                            (int) (RealTime.millis() / 1_000L - EPOCH_ORIGIN_SECONDS)),
                    environment.getProperty(PREFIX + "resend-after-ms", Long.class, 2_000L));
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
