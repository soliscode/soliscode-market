/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.kafka;

import java.util.Map;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/// T-0197: the `market.event-feed.*` settings of the Kafka output process.
///
/// The venue's queue paths default to the venue's own settings (`market.persistence.*`,
/// `market.admin.broadcast.log-path`) in the shared configuration overlay; the orchestrator's
/// `event-feed` role passes the venue id, the bootstrap servers and the role-driven admin broadcast
/// path on the command line.
///
/// @param venueId the venue id, the second segment of every topic name
/// @param topicPrefix the first segment of every topic name
/// @param bootstrapServers the Kafka cluster
/// @param commandLogPath the venue's command log directory (T-0524: not read on a matching cluster)
/// @param eventLogPath the venue's event log directory (the book-changed log is inside it; not read on a
///        matching cluster)
/// @param adminBroadcastPath the venue's admin broadcast directory (T-0524: optional on a matching cluster)
/// @param rfqEventLogPath T-0307 (ADR 049 §7): the venue's RFQ event journal; blank or unset means
///        where the venue keeps it, `<event-log-path>-rfq/events`. Optional: a venue that never writes
///        it runs the feed as before, its `rfq-events` source not present
/// @param checkpointFile the feed's checkpoint file (never inside a venue directory)
/// @param adminRestUrl the admin-active process's base URL for the reference-data resync, or none
/// @param adminApiKey the `X-Admin-Key` for that API, or none
/// @param adminRestTimeoutMillis per-request timeout for that API
/// @param codec the venue's command-log codec (`SBE` or `TEXT`, as `market.codec.type`)
/// @param partitions partitions for new topics (0 = broker default)
/// @param replicationFactor replication factor for new topics (0 = broker default)
/// @param eventRetentionMillis `retention.ms` for new event topics: 30 days by default (ADR-037 open
///        question 4 — longer regulatory retention is a downstream archive's job); 0 = broker default
/// @param lingerMillis the producer's `linger.ms`
/// @param maxBlockMillis the producer's `max.block.ms`
/// @param maxPending operations queued or unacknowledged before the feed pauses its sources
/// @param checkpointIntervalMillis how often the output is committed and the checkpoint saved
/// @param statusIntervalMillis how often `feed-status` is published
/// @param producer extra producer properties (e.g. `security.protocol`), applied last
@ConfigurationProperties("market.event-feed")
public record EventFeedProperties(
        String venueId,
        @DefaultValue("market") String topicPrefix,
        String bootstrapServers,
        @Nullable String commandLogPath,
        @Nullable String eventLogPath,
        @Nullable String adminBroadcastPath,
        @Nullable String rfqEventLogPath,
        String checkpointFile,
        @Nullable String adminRestUrl,
        @Nullable String adminApiKey,
        @DefaultValue("2000") long adminRestTimeoutMillis,
        @DefaultValue("SBE") String codec,
        @DefaultValue("0") int partitions,
        @DefaultValue("0") short replicationFactor,
        @DefaultValue("2592000000") long eventRetentionMillis,
        @DefaultValue("20") long lingerMillis,
        @DefaultValue("5000") long maxBlockMillis,
        @DefaultValue("10000") long maxPending,
        @DefaultValue("1000") long checkpointIntervalMillis,
        @DefaultValue("1000") long statusIntervalMillis,
        @Nullable Map<String, String> producer) {
}
