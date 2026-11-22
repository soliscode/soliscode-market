/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/// `market.sequencer.*` sequencer connection settings (T-0145 — formerly
/// the `MarketProperties.Sequencer` nested record). Currently schema-only:
/// no bean consumes these keys yet; the record preserves the documented
/// configuration surface 1:1 with the pre-split root.
///
/// @param connectTimeoutMs connection timeout
/// @param backoffInitialMs initial backoff delay
/// @param backoffMaxMs maximum backoff delay
/// @param startupMaxWaitSeconds max startup wait
/// @param drainTimeoutMs drain timeout
@ConfigurationProperties(prefix = "market.sequencer")
public record SequencerProperties(
        int connectTimeoutMs,
        int backoffInitialMs,
        int backoffMaxMs,
        int startupMaxWaitSeconds,
        int drainTimeoutMs
) {}
