/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.List;

import com.soliscode.market.api.ConfigKey;
import com.soliscode.market.api.ConfigKeyRegistrar;

/// Contributes `RiskKeys` constants to the `ConfigKeyCatalog`.
/// Feature 031 Phase 2.
///
/// Registered as a Spring `@Bean` in `market-app`'s
/// `RiskBeansConfiguration`; not `@Component`-scanned so `market-session`
/// remains framework-annotation-free per the constitution.
public final class RiskKeysRegistrar implements ConfigKeyRegistrar {

    /// Creates a registrar contributing the static `RiskKeys` constants.
    public RiskKeysRegistrar() {
    }

    @Override
    public List<ConfigKey<?>> keys() {
        // T-0280: all eight, so each can be turned off and on through the admin API.
        return List.copyOf(RiskKeys.BY_LIMIT_TYPE.values());
    }
}
