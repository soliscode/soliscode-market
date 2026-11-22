/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ConfigKey;

import static org.assertj.core.api.Assertions.assertThat;

/// Unit tests for [RateLimitKeysRegistrar] and [RiskKeysRegistrar] (T-0164):
/// each registrar contributes exactly the keys its module owns to the global
/// `ConfigKeyCatalog`.
@Tag("unit")
class ConfigKeysRegistrarTest {

    @Test
    @DisplayName("rate limit registrar exposes every rate limit key")
    void rateLimitRegistrarExposesEveryRateLimitKey() {
        RateLimitKeys keys = new RateLimitKeys(RateLimitSettings.Defaults.standard(true),
                SessionRateLimitOverrides.none());
        var registrar = new RateLimitKeysRegistrar(keys);

        assertThat(registrar.keys()).containsExactlyElementsOf(keys.all());
        assertThat(registrar.keys().stream().map(ConfigKey::name)).contains(
                RateLimitKeys.SESSION_CAPACITY_NAME,
                RateLimitKeys.WARNING_THRESHOLD_NAME);
    }

    @Test
    @DisplayName("risk registrar exposes every risk key")
    void riskRegistrarExposesEveryRiskKey() {
        // T-0280: all eight, so each can be turned off and on through the admin API.
        var registrar = new RiskKeysRegistrar();

        assertThat(registrar.keys()).containsExactlyInAnyOrderElementsOf(RiskKeys.BY_LIMIT_TYPE.values());
        assertThat(registrar.keys()).hasSize(LimitType.values().length);
    }
}
