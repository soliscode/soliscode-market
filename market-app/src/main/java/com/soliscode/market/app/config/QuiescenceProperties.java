/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/// `market.quiescence.*` planned primary-handoff settings for Topology
/// B/C (T-0145 — formerly the `MarketProperties.Quiescence` nested
/// record).
///
/// `minQuietSeconds` deliberately has **no** binding-layer default —
/// defaulting was rejected in T-0049 because it would defeat the
/// fail-fast guarantee `MarketConfigValidator` provides for production
/// clusters (an unset value must fail Topology B/C validation, not
/// silently become a number).
///
/// @param minQuietSeconds minimum seconds with zero active orders before a
///        planned handoff is allowed; required in Topology B/C
/// @param matchingRecoveryTimeoutSeconds maximum seconds to wait for matching
///        layer recovery to complete (0 = no timeout)
/// @param sessionRecoveryTimeoutSeconds maximum seconds to wait for session
///        layer catch-up to complete (0 = no timeout)
@ConfigurationProperties(prefix = "market.quiescence")
public record QuiescenceProperties(
        int minQuietSeconds,
        int matchingRecoveryTimeoutSeconds,
        int sessionRecoveryTimeoutSeconds
) {}
