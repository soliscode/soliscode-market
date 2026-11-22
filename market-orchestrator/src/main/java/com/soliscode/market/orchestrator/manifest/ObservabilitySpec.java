/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.manifest;

/// Per-deployment observability endpoints (Prometheus scrape interval,
/// Loki endpoint). Configures the orchestrator's own pipeline; the
/// venue's normal Micrometer / Logback config is unaffected.
///
/// @param prometheusScrapeIntervalSeconds Prometheus scrape pacing
/// @param lokiEndpoint Loki ingestion URL (or `null` to disable log
///   forwarding — files remain on disk regardless)
public record ObservabilitySpec(
    int prometheusScrapeIntervalSeconds,
    String lokiEndpoint
) {
    /// Validates that the Prometheus scrape interval is positive.
    public ObservabilitySpec {
        if (prometheusScrapeIntervalSeconds <= 0) {
            throw new IllegalArgumentException(
                "prometheusScrapeIntervalSeconds must be positive");
        }
    }
}
