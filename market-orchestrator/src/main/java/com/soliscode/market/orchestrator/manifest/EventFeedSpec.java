/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.manifest;

import java.util.List;

import org.jspecify.annotations.Nullable;

/// T-0197: how the orchestrator launches the market event feed's Kafka output (the `event-feed`
/// role, ADR-037 §1). The feed is its own artefact (`market-event-feed-*-boot.jar`), not a profile
/// of the venue jar, so `kafka-clients` never reaches a venue process (rule I-1).
///
/// The feed reads the venue's command log and event log paths from the deployment's config overlay
/// (the venue's own `market.persistence.*` settings) and the admin broadcast from the role-driven
/// broadcast path, so only the Kafka side is declared here.
///
/// @param jar absolute path to the feed's executable JAR on the host
/// @param bootstrapServers the Kafka cluster the feed publishes to (production: the existing
///   cluster; ADR-037 open question 1)
/// @param venueId the venue id, the second segment of every topic name
/// @param httpPort the feed's Actuator port (health and lag metrics)
/// @param checkpointFile the feed's checkpoint file, outside every venue directory, or `null` for
///   `<transportRoot>/event-feed/feed.checkpoint`
/// @param jvmOptions extra JVM options (heap sizing, `-XX:ActiveProcessorCount`, …), or `null`; CPU
///   pinning outside the venue's isolated cores (rule I-4) is applied by the host (cgroups /
///   `taskset`), not here
public record EventFeedSpec(
    String jar,
    String bootstrapServers,
    String venueId,
    int httpPort,
    @Nullable String checkpointFile,
    @Nullable List<String> jvmOptions
) {
    /// Validates the required fields and copies the JVM options.
    public EventFeedSpec {
        if (jar == null || jar.isBlank()) {
            throw new IllegalArgumentException("EventFeedSpec.jar is required");
        }
        if (bootstrapServers == null || bootstrapServers.isBlank()) {
            throw new IllegalArgumentException("EventFeedSpec.bootstrapServers is required");
        }
        if (venueId == null || venueId.isBlank()) {
            throw new IllegalArgumentException("EventFeedSpec.venueId is required");
        }
        if (httpPort <= 0) {
            throw new IllegalArgumentException("EventFeedSpec.httpPort must be positive");
        }
        jvmOptions = jvmOptions == null ? List.of() : List.copyOf(jvmOptions);
    }
}
