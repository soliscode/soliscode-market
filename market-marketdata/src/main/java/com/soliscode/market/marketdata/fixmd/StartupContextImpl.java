/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.fixmd.spi.MdFixFormatPlugin;
import com.soliscode.market.api.fixmd.spi.MergedFixDictionary;
import com.soliscode.market.api.fixmd.spi.StartupContext;

/// Internal implementation of the [StartupContext] SPI, constructed once per plugin
/// at boot by [MdFixPluginRegistry] and discarded immediately after `start` returns.
///
/// Plugins MUST NOT retain a reference past `start` — there is no thread safety
/// guarantee on this implementation past the startup thread's window.
public final class StartupContextImpl implements StartupContext {

    private final @Nullable MdFixFormatPlugin basePlugin;
    private final Map<String, String> pluginConfigMap;
    private final MergedFixDictionary effectiveDict;

    /// Creates a boot-time startup context for a single plugin's `start` call.
    ///
    /// @param basePluginArg      the base plugin this plugin overlays, or null
    /// @param pluginConfigMapArg the plugin's opaque `config.*` map
    /// @param effectiveDictArg   the merged effective FIX dictionary
    public StartupContextImpl(
            final @Nullable MdFixFormatPlugin basePluginArg,
            final Map<String, String> pluginConfigMapArg,
            final MergedFixDictionary effectiveDictArg) {
        this.basePlugin = basePluginArg;
        this.pluginConfigMap = Map.copyOf(Objects.requireNonNull(pluginConfigMapArg, "pluginConfigMap"));
        this.effectiveDict = Objects.requireNonNull(effectiveDictArg, "effectiveDict");
    }

    @Override
    public Optional<MdFixFormatPlugin> base() {
        return Optional.ofNullable(basePlugin);
    }

    @Override
    public Map<String, String> pluginConfig() {
        return pluginConfigMap;
    }

    @Override
    public MergedFixDictionary effectiveDictionary() {
        return effectiveDict;
    }
}
