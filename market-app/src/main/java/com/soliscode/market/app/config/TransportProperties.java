/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;

/// `market.transport.*` transport-layer settings (T-0145 — formerly the
/// `MarketProperties.TransportConfig` nested record).
///
/// @param type transport type
/// @param matchingHost matching engine host
/// @param matchingPort matching engine port
/// @param marketDataHost market data host
/// @param marketDataPort market data port
/// @param inboundQueueCapacity inbound queue capacity (default 4096)
/// @param outboundQueueCapacity outbound queue capacity (default 4096)
@ConfigurationProperties(prefix = "market.transport")
public record TransportProperties(
        TransportType type,
        @Nullable String matchingHost,
        int matchingPort,
        @Nullable String marketDataHost,
        int marketDataPort,
        Integer inboundQueueCapacity,
        Integer outboundQueueCapacity
) {
    /// Canonical constructor — applies the queue-capacity defaults that
    /// every pre-split consumer used as its null-block fallback.
    public TransportProperties {
        if (inboundQueueCapacity == null) {
            inboundQueueCapacity = 4096;
        }
        if (outboundQueueCapacity == null) {
            outboundQueueCapacity = 4096;
        }
    }

    /// Transport implementation type.
    public enum TransportType {
        /// In-process pass-by-reference.
        IN_PROCESS,
        /// TCP socket transport.
        SOCKET,
        /// High-performance transport (Aeron/DPDK).
        HIGH_PERF
    }
}
