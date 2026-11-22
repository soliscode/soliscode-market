/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.sequencer;

import org.agrona.concurrent.status.CountersManager;

/// Agrona counter slot descriptors for sequencer metrics.
///
/// All counters are claimed at startup (no runtime allocation). The sequencer thread writes;
/// the `MetricsReporter` thread reads.
public final class SequencerMetrics {

    private SequencerMetrics() { /* utility class */ }

    /// Claims the counter for total commands sequenced by this shard.
    ///
    /// @param mgr the Agrona counters manager
    /// @param shardId logical shard identifier
    /// @return the allocated counter slot id
    public static int claimCommandsSequenced(final CountersManager mgr, final int shardId) {
        return mgr.allocate("sequencer.commands.sequenced.shard-" + shardId);
    }

    /// Claims the counter for last drain batch size.
    ///
    /// @param mgr the Agrona counters manager
    /// @param shardId logical shard identifier
    /// @return the allocated counter slot id
    public static int claimDrainBatchSize(final CountersManager mgr, final int shardId) {
        return mgr.allocate("sequencer.drain.batch-size.shard-" + shardId);
    }

    /// Claims the counter for inbound queue depth at last check.
    ///
    /// @param mgr the Agrona counters manager
    /// @param shardId logical shard identifier
    /// @return the allocated counter slot id
    public static int claimQueueDepth(final CountersManager mgr, final int shardId) {
        return mgr.allocate("sequencer.queue.depth.shard-" + shardId);
    }

    /// Claims the counter for sequencer-to-log append latency in nanoseconds.
    ///
    /// @param mgr the Agrona counters manager
    /// @param shardId logical shard identifier
    /// @return the allocated counter slot id
    public static int claimAppendLatencyNs(final CountersManager mgr, final int shardId) {
        return mgr.allocate("sequencer.append.latency.ns.shard-" + shardId);
    }
}
