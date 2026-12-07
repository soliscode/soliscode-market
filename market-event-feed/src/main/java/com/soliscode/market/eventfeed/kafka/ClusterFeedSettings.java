/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.kafka;

import java.util.ArrayList;
import java.util.List;

import org.springframework.core.env.Environment;

import com.soliscode.market.aggregation.OutputFollower;
import com.soliscode.market.aggregation.ShardSource;

import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;

/// T-0524 (ADR 063, section 4): the settings of a feed that reads a matching cluster's output, as settlement's
/// (ADR 062):
///
/// - `market.event-feed.cluster.ingress-endpoints`: shard 0's members, as the venue's
///   `market.transport.matching-channel.cluster.ingress-endpoints`; empty (the default), the feed reads
///   Topology B's queues.
/// - `market.event-feed.cluster.shards` (default 1), and `market.event-feed.cluster.shard-<n>.ingress-endpoints`
///   for each shard `n` from 1.
/// - `market.event-feed.cluster.replay-endpoint` (required): where the members' archives send the feed's
///   replays, this host and a port.
/// - `market.event-feed.cluster.archive-response-endpoint` and `.egress-endpoint`: where the archives and the
///   clusters answer; by default the replay endpoint's host, any port.
/// - `market.event-feed.cluster.aeron-dir`: the feed's embedded media driver; by default a directory of its own.
///
/// `market.output.resume-after-fork` is read as the venue reads it (ADR 063, section 1, rule 4).
final class ClusterFeedSettings {

    /// The prefix of the settings.
    static final String PREFIX = "market.event-feed.cluster.";

    private ClusterFeedSettings() {
    }

    /// Whether the feed reads a matching cluster.
    ///
    /// @param environment the settings
    /// @return whether shard 0's ingress endpoints are set
    static boolean reads(final Environment environment) {
        return !environment.getProperty(PREFIX + "ingress-endpoints", "").isBlank();
    }

    /// Starts the feed's own media driver.
    ///
    /// @param environment the settings
    /// @return the driver
    static MediaDriver launchDriver(final Environment environment) {
        MediaDriver.Context context = new MediaDriver.Context().threadingMode(ThreadingMode.SHARED)
                .dirDeleteOnStart(true).dirDeleteOnShutdown(true);
        String dir = environment.getProperty(PREFIX + "aeron-dir", "");
        if (!dir.isBlank()) {
            context.aeronDirectoryName(dir);
        } else {
            context.aeronDirectoryName(context.aeronDirectoryName() + "-event-feed-" + ProcessHandle.current().pid());
        }
        return MediaDriver.launch(context);
    }

    /// The follower's settings.
    ///
    /// @param environment the settings
    /// @param aeronDirectory the feed's media driver
    /// @return the settings
    /// @throws IllegalStateException if the replay endpoint is not set, or an ingress endpoint is not of the cluster's
    ///         port layout
    static OutputFollower.Settings follower(final Environment environment, final String aeronDirectory) {
        String replay = environment.getProperty(PREFIX + "replay-endpoint", "").strip();
        if (replay.isEmpty()) {
            throw new IllegalStateException("the event feed on a matching cluster (" + PREFIX + "ingress-endpoints) "
                    + "requires " + PREFIX + "replay-endpoint: where the members' archives send its replays, this host "
                    + "and a port (ADR 063)");
        }
        int colon = replay.lastIndexOf(':');
        String anyPort = (colon < 0 ? replay : replay.substring(0, colon)) + ":0";
        int count = environment.getProperty(PREFIX + "shards", Integer.class, 1);
        if (count < 1) {
            throw new IllegalStateException(PREFIX + "shards must be at least 1: " + count);
        }
        List<ShardSource> shards = new ArrayList<>();
        for (int shard = 0; shard < count; shard++) {
            String key = PREFIX + (shard == 0 ? "" : "shard-" + shard + ".") + "ingress-endpoints";
            try {
                shards.add(ShardSource.ofIngressEndpoints(environment.getProperty(key, "")));
            } catch (final IllegalArgumentException e) {
                throw new IllegalStateException(key + ": " + e.getMessage(), e);
            }
        }
        return new OutputFollower.Settings(shards, aeronDirectory, replay,
                environment.getProperty(PREFIX + "archive-response-endpoint", anyPort),
                environment.getProperty(PREFIX + "egress-endpoint", anyPort));
    }
}
