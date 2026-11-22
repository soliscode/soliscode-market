/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/// `market.codec.*` codec settings (T-0145 — formerly the
/// `MarketProperties.CodecConfig` nested record).
///
/// @param type codec type
@ConfigurationProperties(prefix = "market.codec")
public record CodecProperties(
        CodecType type
) {
    /// Codec implementation type.
    public enum CodecType {
        /// Simple Binary Encoding.
        SBE,
        /// Human-readable text codec.
        TEXT
    }
}
