/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.kafka;

import java.util.Map;
import java.util.Optional;

/// T-0197: how [KafkaFeedSink] reaches the cluster and lays out its topics.
///
/// @param bootstrapServers the cluster's `bootstrap.servers`
/// @param partitions partitions for new topics, or empty for the broker default
/// @param replicationFactor replication factor for new topics, or empty for the broker default
/// @param eventRetentionMillis `retention.ms` for new event topics, or 0 for the broker default
/// @param lingerMillis the producer's `linger.ms`
/// @param maxBlockMillis the producer's `max.block.ms` (how long one send waits for metadata
///        before the publisher retries it)
/// @param maxPending operations queued or unacknowledged before the feed pauses its sources
/// @param producerOverrides extra producer properties (e.g. security settings), applied last
public record KafkaFeedSettings(String bootstrapServers, Optional<Integer> partitions,
        Optional<Short> replicationFactor, long eventRetentionMillis, long lingerMillis, long maxBlockMillis,
        long maxPending, Map<String, String> producerOverrides) {

    /// Default `retention.ms` of the event topics: 30 days (ADR-037 open question 4).
    public static final long DEFAULT_EVENT_RETENTION_MILLIS = 30L * 24 * 60 * 60 * 1000;

    /// Validates the settings and copies the overrides.
    public KafkaFeedSettings {
        if (bootstrapServers == null || bootstrapServers.isBlank()) {
            throw new IllegalArgumentException("bootstrapServers is required");
        }
        if (maxPending < 1) {
            throw new IllegalArgumentException("maxPending must be >= 1: " + maxPending);
        }
        producerOverrides = Map.copyOf(producerOverrides);
    }

    /// Settings with broker-default partitions and replication, 30-day event retention and the
    /// default producer tuning.
    ///
    /// @param bootstrapServers the cluster's `bootstrap.servers`
    /// @return default settings for that cluster
    public static KafkaFeedSettings defaults(final String bootstrapServers) {
        return new KafkaFeedSettings(bootstrapServers, Optional.empty(), Optional.empty(),
                DEFAULT_EVENT_RETENTION_MILLIS, 20L, 5_000L, 10_000L, Map.of());
    }

    /// Returns a copy with a different pause threshold.
    ///
    /// @param max operations queued or unacknowledged before the feed pauses
    /// @return the new settings
    public KafkaFeedSettings withMaxPending(final long max) {
        return new KafkaFeedSettings(bootstrapServers, partitions, replicationFactor, eventRetentionMillis,
                lingerMillis, maxBlockMillis, max, producerOverrides);
    }
}
