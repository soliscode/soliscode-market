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
/// @param readBack what the replica keeps and answers for gateways (T-0543)
/// @param rfqOutput T-0617 (ADR 067, section 10): RFQ's cluster and the replica's reader of its output
///        ([RfqOutput#settings]), or `null`: the replica reads no RFQ
public record ReplicaSettings(Path directory, List<ShardSource> shards, Duration checkpointInterval,
        Duration logReadInterval, Duration checkpointHistory, String aeronDirectory, String replayEndpoint,
        String archiveResponseEndpoint, String egressEndpoint, @Nullable String checkpointEndpoint,
        List<String> peers, @Nullable Path readinessFile, ReadBack readBack,
        OutputFollower.@Nullable Settings rfqOutput) {

    /// T-0543 (ADR 056, "Settings") — what a replica keeps for gateways, and where it answers them.
    /// The retention and the hold are part of a replica's state: every replica is given the same,
    /// and a replica refuses a checkpoint of other values.
    ///
    /// @param clOrdIdRetention how long a used `ClOrdID` is kept after its order closed, in the
    ///        shard's log time
    /// @param reportHold how long a report is held in a logged-on session's tail, in the log time
    ///        of the session's gateway
    /// @param gatewayEndpoint where this replica answers gateways (`host:port`), or `null` if it
    ///        answers none
    /// @param totalsInterval T-0584: how often the totals' changes are published to the gateways that
    ///        subscribe (`market.aggregation.totals-interval`)
    public record ReadBack(Duration clOrdIdRetention, Duration reportHold, @Nullable String gatewayEndpoint,
            Duration totalsInterval) {

        /// The default interval of the totals' publications: 10 ms.
        public static final Duration DEFAULT_TOTALS_INTERVAL = Duration.ofMillis(10);

        /// The defaults: 10 minutes, 30 seconds, and no endpoint.
        public static final ReadBack DEFAULTS = new ReadBack(
                Duration.ofNanos(ReadBackState.DEFAULT_CLORDID_RETENTION_NANOS),
                Duration.ofNanos(ReadBackState.DEFAULT_REPORT_HOLD_NANOS), null, DEFAULT_TOTALS_INTERVAL);

        /// With the default interval of the totals' publications.
        ///
        /// @param clOrdIdRetentionArg how long a used `ClOrdID` is kept after its order closed
        /// @param reportHoldArg how long a report is held in a logged-on session's tail
        /// @param gatewayEndpointArg where this replica answers gateways, or `null`
        public ReadBack(final Duration clOrdIdRetentionArg, final Duration reportHoldArg,
                final @Nullable String gatewayEndpointArg) {
            this(clOrdIdRetentionArg, reportHoldArg, gatewayEndpointArg, DEFAULT_TOTALS_INTERVAL);
        }

        /// Checks that the retention and the hold are positive.
        public ReadBack {
            if (clOrdIdRetention.isNegative() || clOrdIdRetention.isZero() || reportHold.isNegative()
                    || reportHold.isZero()) {
                throw new IllegalArgumentException("the ClOrdID retention and the report hold are positive, not "
                        + clOrdIdRetention + " and " + reportHold);
            }
            if (totalsInterval.isNegative() || totalsInterval.isZero()) {
                throw new IllegalArgumentException("the totals' interval is positive, not " + totalsInterval);
            }
        }
    }

    /// Settings that read no RFQ.
    ///
    /// @param directoryArg the replica's directory
    /// @param shardsArg the shards that it reads
    /// @param checkpointIntervalArg how often a checkpoint is written
    /// @param logReadIntervalArg the least time between two reads of a shard's log
    /// @param checkpointHistoryArg how long one checkpoint an hour is kept
    /// @param aeronDirectoryArg the replica's media driver
    /// @param replayEndpointArg where the members' archives send replays
    /// @param archiveResponseEndpointArg where the members' archives answer
    /// @param egressEndpointArg where the shards' clusters answer
    /// @param checkpointEndpointArg where this replica answers requests for its checkpoint, or `null`
    /// @param peersArg the other replicas' checkpoint endpoints
    /// @param readinessFileArg the file written while the replica is ready, or `null`
    /// @param readBackArg what the replica keeps and answers for gateways
    public ReplicaSettings(final Path directoryArg, final List<ShardSource> shardsArg,
            final Duration checkpointIntervalArg, final Duration logReadIntervalArg,
            final Duration checkpointHistoryArg, final String aeronDirectoryArg, final String replayEndpointArg,
            final String archiveResponseEndpointArg, final String egressEndpointArg,
            final @Nullable String checkpointEndpointArg, final List<String> peersArg,
            final @Nullable Path readinessFileArg, final ReadBack readBackArg) {
        this(directoryArg, shardsArg, checkpointIntervalArg, logReadIntervalArg, checkpointHistoryArg,
                aeronDirectoryArg, replayEndpointArg, archiveResponseEndpointArg, egressEndpointArg,
                checkpointEndpointArg, peersArg, readinessFileArg, readBackArg, null);
    }

    /// Settings with the defaults of what a replica keeps for gateways, and no gateway endpoint.
    ///
    /// @param directoryArg the replica's directory
    /// @param shardsArg the shards that it reads
    /// @param checkpointIntervalArg how often a checkpoint is written
    /// @param logReadIntervalArg the least time between two reads of a shard's log
    /// @param checkpointHistoryArg how long one checkpoint an hour is kept
    /// @param aeronDirectoryArg the replica's media driver
    /// @param replayEndpointArg where the members' archives send replays
    /// @param archiveResponseEndpointArg where the members' archives answer
    /// @param egressEndpointArg where the shards' clusters answer
    /// @param checkpointEndpointArg where this replica answers requests for its checkpoint, or `null`
    /// @param peersArg the other replicas' checkpoint endpoints
    /// @param readinessFileArg the file written while the replica is ready, or `null`
    public ReplicaSettings(final Path directoryArg, final List<ShardSource> shardsArg,
            final Duration checkpointIntervalArg, final Duration logReadIntervalArg,
            final Duration checkpointHistoryArg, final String aeronDirectoryArg, final String replayEndpointArg,
            final String archiveResponseEndpointArg, final String egressEndpointArg,
            final @Nullable String checkpointEndpointArg, final List<String> peersArg,
            final @Nullable Path readinessFileArg) {
        this(directoryArg, shardsArg, checkpointIntervalArg, logReadIntervalArg, checkpointHistoryArg,
                aeronDirectoryArg, replayEndpointArg, archiveResponseEndpointArg, egressEndpointArg,
                checkpointEndpointArg, peersArg, readinessFileArg, ReadBack.DEFAULTS);
    }

    /// Copies the lists, and checks that the replay endpoint is a host and a port.
    public ReplicaSettings {
        shards = List.copyOf(shards);
        peers = List.copyOf(peers);
        hostOf(replayEndpoint);
    }

    /// T-0617: these settings, reading RFQ's output with the given reader's settings.
    ///
    /// @param rfqOutputArg RFQ's cluster and the reader's endpoints, or `null` to read no RFQ
    /// @return the settings
    public ReplicaSettings withRfqOutput(final OutputFollower.@Nullable Settings rfqOutputArg) {
        return new ReplicaSettings(directory, shards, checkpointInterval, logReadInterval, checkpointHistory,
                aeronDirectory, replayEndpoint, archiveResponseEndpoint, egressEndpoint, checkpointEndpoint, peers,
                readinessFile, readBack, rfqOutputArg);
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
