/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.soliscode.market.api.ConfigKey;
import com.soliscode.market.api.ConfigKeyCatalog;
import com.soliscode.market.api.ConfigKeyRegistrar;

/// Aggregates every `ConfigKeyRegistrar` bean into a single flat catalog
/// keyed on `ConfigKey.name()`. Feature 031 Phase 2.
///
/// Duplicate key names across registrars throw `IllegalStateException`
/// at construction so ambiguity is caught at startup rather than at
/// runtime resolution.
///
/// Thread safety: immutable after construction. Safe for concurrent
/// reads from any thread.
public final class ConfigKeyCatalogImpl implements ConfigKeyCatalog {

    private final Map<String, ConfigKey<?>> byName;

    /// Builds the catalog from the list of registrars discovered in the
    /// Spring context. The constructor iterates every registrar and its
    /// keys; duplicates are a fatal misconfiguration.
    ///
    /// @param registrars every `ConfigKeyRegistrar` bean in the context;
    ///                   empty list is permitted (yields empty catalog)
    public ConfigKeyCatalogImpl(final List<ConfigKeyRegistrar> registrars) {
        Map<String, ConfigKey<?>> map = new HashMap<>();
        if (registrars != null) {
            for (final ConfigKeyRegistrar r : registrars) {
                for (final ConfigKey<?> k : r.keys()) {
                    ConfigKey<?> prior = map.put(k.name(), k);
                    if (prior != null && !prior.equals(k)) {
                        throw new IllegalStateException(
                                "duplicate ConfigKey name '" + k.name()
                                        + "' across registrars; each key must be "
                                        + "declared by exactly one registrar");
                    }
                }
            }
        }
        this.byName = Collections.unmodifiableMap(map);
    }

    @Override
    public Optional<ConfigKey<?>> find(final String name) {
        return Optional.ofNullable(byName.get(name));
    }

    @Override
    public Collection<ConfigKey<?>> all() {
        return byName.values();
    }

    @Override
    public int size() {
        return byName.size();
    }
}
