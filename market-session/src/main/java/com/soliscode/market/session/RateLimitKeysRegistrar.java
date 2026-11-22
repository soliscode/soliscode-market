/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.List;

import com.soliscode.market.api.ConfigKey;
import com.soliscode.market.api.ConfigKeyRegistrar;

/// Registers the throttle's runtime keys (T-0159, T-0375) with the global `ConfigKeyCatalog`.
/// Wired as a `@Bean` in `market-app`, whatever `market.rate-limit.enabled` says, so
/// `market-session` stays annotation-free per the constitution.
public final class RateLimitKeysRegistrar implements ConfigKeyRegistrar {

    private final RateLimitKeys keys;

    /// Creates a registrar exposing the given rate-limit keys.
    ///
    /// @param keysArg the boot-seeded rate-limit keys
    public RateLimitKeysRegistrar(final RateLimitKeys keysArg) {
        this.keys = keysArg;
    }

    @Override
    public List<ConfigKey<?>> keys() {
        return keys.all();
    }
}
