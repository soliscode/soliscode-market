/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.List;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;

/// `market.metrics.*` metrics-export settings (T-0145 — formerly the
/// `MarketProperties.Metrics` nested record).
///
/// Note: bean wiring currently consumes only the raw
/// `market.metrics.enabled` key via `@ConditionalOnProperty`
/// (`MetricsConfiguration`); this record keeps the schema typed and
/// documented for the remaining keys.
///
/// @param enabled whether metrics are enabled
/// @param reportingIntervalSeconds reporting interval
/// @param latencySampleRate latency sampling rate
/// @param export export settings
@ConfigurationProperties(prefix = "market.metrics")
public record MetricsProperties(
        boolean enabled,
        int reportingIntervalSeconds,
        int latencySampleRate,
        @Nullable MetricsExport export
) {
    /// Metrics export target configuration.
    ///
    /// @param types export target types (e.g. prometheus, jmx)
    public record MetricsExport(
            @Nullable List<String> types
    ) {}
}
