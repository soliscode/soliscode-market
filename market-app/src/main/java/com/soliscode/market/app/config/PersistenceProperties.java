/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;

/// `market.persistence.*` persistence-layer settings (T-0145 — formerly
/// the `MarketProperties.Persistence` nested record).
///
/// @param enabled whether persistence is enabled
/// @param snapshotIntervalSeconds snapshot interval
/// @param commandLogPath path to command log
/// @param eventLogPath path to event log
/// @param snapshotPath path to snapshots
@ConfigurationProperties(prefix = "market.persistence")
public record PersistenceProperties(
        boolean enabled,
        int snapshotIntervalSeconds,
        @Nullable String commandLogPath,
        @Nullable String eventLogPath,
        @Nullable String snapshotPath
) {}
