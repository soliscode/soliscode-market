/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.Map;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

/// Configuration of the pluggable order-entry FIX dialects (F-040 / ADR-036), bound from
/// `market.oe-fix.*`:
///
/// ```yaml
/// market:
///   oe-fix:
///     enabled: true                          # default
///     default-dialect: fix.4.4.oe.standard   # default
///     dialects:                              # SenderCompID -> formatId (used from T-0181)
///       ACMECLIENT: fix.4.4.acme
///     plugins:
///       fix.4.4.acme:
///         enabled: true                      # default; false keeps the plugin out of the registry
///         config: { some-key: some-value }   # passed to the plugin's start(), opaque to the venue
/// ```
///
/// @param enabled whether the order-entry dialect registry is built (order entry needs it)
/// @param defaultDialect the format id used by a session with no entry in `dialects`; start-up is
///        refused if it cannot be used (FIX 5.0 SP2 cannot with session replication, until #491)
/// @param dialects per-session dialect binding: SenderCompID to format id
/// @param plugins per-plugin settings, keyed by format id
@ConfigurationProperties(prefix = "market.oe-fix")
public record OeFixProperties(
        @DefaultValue("true") boolean enabled,
        String defaultDialect,
        Map<String, String> dialects,
        Map<String, PluginEntry> plugins) {

    /// The in-tree FIX 4.4 dialect, the default.
    public static final String DEFAULT_DIALECT = "fix.4.4.oe.standard";

    /// Binds the properties, applying the defaults for absent values: the in-tree FIX 4.4
    /// dialect as the default, no per-session bindings, no per-plugin settings.
    @ConstructorBinding
    public OeFixProperties {
        defaultDialect = defaultDialect == null || defaultDialect.isBlank()
                ? DEFAULT_DIALECT : defaultDialect.trim();
        dialects = Map.copyOf(dialects != null ? dialects : Map.of());
        plugins = Map.copyOf(plugins != null ? plugins : Map.of());
    }

    /// Creates the defaults: enabled, the in-tree FIX 4.4 dialect, no per-session bindings.
    public OeFixProperties() {
        this(true, DEFAULT_DIALECT, Map.of(), Map.of());
    }

    /// Returns whether the plugin with this format id is enabled (it is unless configured off).
    ///
    /// @param formatId the plugin's format id
    /// @return `false` only if `plugins.<formatId>.enabled` (or its `config.enabled`) is `false`
    public boolean isPluginEnabled(final String formatId) {
        PluginEntry entry = plugins.get(formatId);
        return entry == null || entry.isEnabled();
    }

    /// Returns the opaque configuration passed to the plugin with this format id.
    ///
    /// @param formatId the plugin's format id
    /// @return its `config` map (empty if none)
    public Map<String, String> pluginConfig(final String formatId) {
        PluginEntry entry = plugins.get(formatId);
        return entry != null ? entry.config() : Map.of();
    }

    /// One plugin's settings.
    ///
    /// @param enabled whether the plugin is loaded; `null` means not set (enabled)
    /// @param config opaque key/values handed to the plugin at start
    public record PluginEntry(@Nullable Boolean enabled, Map<String, String> config) {

        /// Binds one plugin's settings; an absent `config` is empty.
        @ConstructorBinding
        public PluginEntry {
            config = Map.copyOf(config != null ? config : Map.of());
        }

        /// Creates the defaults: enabled, no configuration.
        public PluginEntry() {
            this(null, Map.of());
        }

        /// Returns whether the plugin is loaded: `enabled` when set, else `config.enabled`
        /// (the form the market-data plugins use), else `true`.
        ///
        /// @return whether the plugin is loaded
        public boolean isEnabled() {
            if (enabled != null) {
                return enabled;
            }
            String fromConfig = config.get("enabled");
            return fromConfig == null || !"false".equalsIgnoreCase(fromConfig.trim());
        }
    }
}
