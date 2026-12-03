/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import org.jspecify.annotations.Nullable;

/// T-0539 (ADR 055, "Settings") — what an aggregation replica is started with.
///
/// @param directory the replica's directory: its checkpoints
/// @param shards the shards that it reads, by shard number
/// @param checkpointInterval how often a checkpoint is written
/// @param logReadInterval the least time between two reads of a shard's log
/// @param checkpointHistory how long one checkpoint an hour is kept
/// @param aeronDirectory the replica's media driver
/// @param replayEndpoint where the members' archives send replays: this host and a port
/// @param archiveResponseEndpoint where the members' archives answer
/// @param egressEndpoint where the shards' clusters answer the client that follows the leader
/// @param checkpointEndpoint where this replica answers requests for its newest checkpoint, or
///        `null` if it answers none
/// @param peers the other replicas' checkpoint endpoints
/// @param readinessFile the file written while the replica is ready, or `null`
public record ReplicaSettings(Path directory, List<ShardSource> shards, Duration checkpointInterval,
        Duration logReadInterval, Duration checkpointHistory, String aeronDirectory, String replayEndpoint,
        String archiveResponseEndpoint, String egressEndpoint, @Nullable String checkpointEndpoint,
        List<String> peers, @Nullable Path readinessFile) {

    /// Copies the lists, and checks that the replay endpoint is a host and a port.
    public ReplicaSettings {
        shards = List.copyOf(shards);
        peers = List.copyOf(peers);
        hostOf(replayEndpoint);
    }

    /// The host of an endpoint.
    ///
    /// @param endpoint `host:port`
    /// @return the host
    /// @throws IllegalArgumentException if the endpoint has no port
    public static String hostOf(final String endpoint) {
        int colon = endpoint.lastIndexOf(':');
        if (colon <= 0 || colon == endpoint.length() - 1) {
            throw new IllegalArgumentException("an endpoint is a host and a port (host:port), not '" + endpoint + "'");
        }
        return endpoint.substring(0, colon);
    }
}
