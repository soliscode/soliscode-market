/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/// `market.drop-copy.*` drop copy broadcast settings (T-0145 — formerly
/// the `MarketProperties.DropCopy` nested record).
///
/// @param enabled whether drop copy is enabled
/// @param port drop copy FIX port
/// @param queueSize per-session queue size
/// @param storePath QFJ FileStore directory path
@ConfigurationProperties(prefix = "market.drop-copy")
public record DropCopyProperties(
        boolean enabled,
        int port,
        int queueSize,
        String storePath
) {}
