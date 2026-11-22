/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.List;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;

/// `market.lease.*` lease manager settings (T-0145 — formerly the
/// `MarketProperties.Lease` nested record).
///
/// `type` deliberately has no default: `MarketConfigValidator` requires
/// etcd endpoints in Topology B/C unless the operator explicitly selects
/// `IN_MEMORY`, so a null type must stay null to keep that check intact.
///
/// @param type lease implementation type
/// @param ttlSeconds lease TTL in seconds
/// @param heartbeatIntervalSeconds heartbeat interval
/// @param etcd etcd connection settings
@ConfigurationProperties(prefix = "market.lease")
public record LeaseProperties(
        LeaseType type,
        int ttlSeconds,
        int heartbeatIntervalSeconds,
        @Nullable EtcdConfig etcd
) {
    /// Lease implementation type.
    public enum LeaseType {
        /// In-memory lease (single process).
        IN_MEMORY,
        /// Etcd-backed distributed lease.
        ETCD
    }

    /// Etcd connection configuration.
    ///
    /// @param endpoints etcd endpoint URLs
    public record EtcdConfig(
            List<String> endpoints
    ) {}
}
