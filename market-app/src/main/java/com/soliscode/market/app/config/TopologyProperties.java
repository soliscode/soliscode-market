/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;

/// Binds the `market.topology` deployment-topology selector (T-0145).
///
/// Extracted from the former `MarketProperties.topology` root component as
/// part of the per-subsystem properties split. The prefix is `market`
/// (not `market.topology`) because the selector is a scalar key directly
/// under `market:`; the binder only binds the declared `topology`
/// component and ignores every other `market.*` subtree.
///
/// @param topology deployment topology; null when the key is absent
///        (e.g. relay processes launched purely via role profiles)
@ConfigurationProperties(prefix = "market")
public record TopologyProperties(
        @Nullable MarketTopology topology
) {}
