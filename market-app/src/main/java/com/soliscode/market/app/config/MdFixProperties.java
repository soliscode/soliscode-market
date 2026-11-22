/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.Map;
import java.util.Objects;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/// `market.md-fix.*` configuration tree for the F-038 FIX market-data plugin
/// subsystem (Decision 9).
///
/// Separate top-level bean from `MarketProperties` per DIA-1: dialect-related config
/// lives under its own namespace so existing `market.sessions.*` keys remain
/// untouched.
///
/// `@ConstructorBinding` is placed on every compact constructor that has a sibling
/// convenience constructor, per `feedback_record_constructor_binding.md` — without
/// it Spring's nested-record binder silently produces nulls under mixed CLI+YAML
/// sources.
///
/// @param enabled        true to activate the FIX market-data plugin subsystem
/// @param pluginDegraded  degraded-mode policy for misbehaving plugins
/// @param frameQueue      frame-queue sizing configuration
/// @param adminPipeline   admin-pipeline configuration
/// @param plugins         per-plugin entries keyed by plugin id
/// @param dialects        per-session dialect binding: SenderCompID to plugin format id (such as
///                        `fix.4.4.standard`); empty means every session uses `defaultDialect`
/// @param defaultDialect  default plugin format id, or empty for none
@ConfigurationProperties(prefix = "market.md-fix")
public record MdFixProperties(
        boolean enabled,
        PluginDegraded pluginDegraded,
        FrameQueue frameQueue,
        AdminPipeline adminPipeline,
        Map<String, PluginEntry> plugins,
        Map<String, String> dialects,
        String defaultDialect) {

    /// Canonical constructor — `@ConstructorBinding` selects this constructor for
    /// Spring's binder, since the record also declares a no-arg convenience
    /// constructor below.
    @ConstructorBinding
    public MdFixProperties {
        if (pluginDegraded == null) {
            pluginDegraded = PluginDegraded.defaults();
        }
        if (frameQueue == null) {
            frameQueue = FrameQueue.defaults();
        }
        if (adminPipeline == null) {
            adminPipeline = AdminPipeline.defaults();
        }
        if (defaultDialect == null) {
            defaultDialect = "";
        }
        plugins = Map.copyOf(plugins != null ? plugins : Map.of());
        dialects = Map.copyOf(dialects != null ? dialects : Map.of());
    }

    /// Convenience constructor that produces an all-defaults instance.
    /// `enabled=true` matches the venue's default `application.yml` (T-0108
    /// sub-scope E, 2026-05-20). Tests that need the subsystem dormant should
    /// pass `enabled=false` explicitly to the canonical constructor.
    public MdFixProperties() {
        this(true, PluginDegraded.defaults(), FrameQueue.defaults(), AdminPipeline.defaults(),
                Map.of(), Map.of(), "");
    }

    /// Returns `true` if a default dialect is configured (non-empty after
    /// trim). The default applies to any inbound `SenderCompID` that has no
    /// explicit entry in [#dialects()].
    ///
    /// @return whether `default-dialect` is set
    public boolean hasDefaultDialect() {
        return !defaultDialect.isEmpty();
    }

    /// Per-plugin entry under `market.md-fix.plugins.<formatId>`.
    ///
    /// @param config opaque per-plugin configuration map (`config.*` keys)
    public record PluginEntry(Map<String, String> config) {
        /// Canonical constructor — defensively copies the config map.
        @ConstructorBinding
        public PluginEntry {
            config = Map.copyOf(Objects.requireNonNullElse(config, Map.of()));
        }

        /// Convenience constructor producing an empty-config entry.
        public PluginEntry() {
            this(Map.of());
        }
    }

    /// Plugin-degraded threshold configuration.
    ///
    /// @param consecutiveFailures number of failures within `windowSeconds` that
    ///                            triggers a `MD-PLUGIN-DEGRADED` admin event
    /// @param windowSeconds       sliding-window length in seconds
    public record PluginDegraded(int consecutiveFailures, int windowSeconds) {
        /// Canonical constructor — selected by `@ConstructorBinding`.
        @ConstructorBinding
        public PluginDegraded {
            // no-op; @ConstructorBinding selects this for nested record binding
        }

        /// Returns an all-defaults `PluginDegraded` instance.
        ///
        /// @return a new `PluginDegraded` with default values
        public static PluginDegraded defaults() {
            return new PluginDegraded(3, 1);
        }
    }

    /// Per-writer frame-queue capacity.
    ///
    /// @param capacity ring capacity in slots
    public record FrameQueue(int capacity) {
        /// Canonical constructor — selected by `@ConstructorBinding`.
        @ConstructorBinding
        public FrameQueue {
            // no-op; @ConstructorBinding selects this for nested record binding
        }

        /// Returns an all-defaults `FrameQueue` instance.
        ///
        /// @return a new `FrameQueue` with default values
        public static FrameQueue defaults() {
            return new FrameQueue(1024);
        }
    }

    /// Admin-event pipeline sizing.
    ///
    /// @param queueCapacity        producer-to-writer queue capacity
    /// @param perPluginPoolCapacity per-plugin pre-allocated event pool size
    public record AdminPipeline(int queueCapacity, int perPluginPoolCapacity) {
        /// Canonical constructor — selected by `@ConstructorBinding`.
        @ConstructorBinding
        public AdminPipeline {
            // no-op; @ConstructorBinding selects this for nested record binding
        }

        /// Returns an all-defaults `AdminPipeline` instance.
        ///
        /// @return a new `AdminPipeline` with default values
        public static AdminPipeline defaults() {
            return new AdminPipeline(256, 16);
        }
    }

}
