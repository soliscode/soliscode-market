/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.List;

import com.soliscode.market.api.ConfigKey;
import com.soliscode.market.api.ConfigKeyRegistrar;

/// Registers the runtime-adjustable market-order collar keys (T-0161) with
/// the global `ConfigKeyCatalog`. Wired as a `@Bean` in `market-app` so
/// `market-matching` stays annotation-free per the constitution.
public final class CollarKeysRegistrar implements ConfigKeyRegistrar {

    private final CollarKeys keys;

    /// Creates a registrar exposing the given collar keys.
    ///
    /// @param keysArg the boot-seeded collar keys
    public CollarKeysRegistrar(final CollarKeys keysArg) {
        this.keys = keysArg;
    }

    @Override
    public List<ConfigKey<?>> keys() {
        return keys.all();
    }
}
