/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/// `market.order-entry.*` order-entry port settings (T-0145 — formerly the
/// `MarketProperties.OrderEntry` nested record).
///
/// @param port TCP port for order entry; `0` when unconfigured (consumers
///        apply their own fallback, preserving the pre-split null-block
///        semantics)
@ConfigurationProperties(prefix = "market.order-entry")
public record OrderEntryProperties(int port) {}
