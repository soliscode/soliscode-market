/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.spi;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// Registry of all loaded {@link MdSbeFormatPlugin}s and
/// {@link MdSbeControlPlane}s. Owns plugin discovery (Rule PLG-2),
/// validation (Rule PLG-3), and lifecycle (`start()` / `stop()`).
///
/// Construction:
///   `new MdSbePluginRegistry()`             — pure `ServiceLoader` discovery
///   `new MdSbePluginRegistry(extras)`       — `ServiceLoader` + explicit list
///                                          (used by the Spring bridge to
///                                          merge in the in-tree default
///                                          plugin without requiring a
///                                          META-INF/services entry to
///                                          ship inside the venue's main
///                                          jar — though it does both,
///                                          for SPI-uniformity per Rule PLG-1)
///
/// After construction the registry holds all discovered plugins in
/// `findAll()`. `start()` invokes each plugin's `start()`; failures of
/// individual plugins do not affect others (Rule PLG-6) — only duplicate
/// `(formatId, schemaVersion)` keys fail the registry's `validate()`
/// (Rule PLG-3).
///
/// Thread safety: methods are not thread-safe; the registry is
/// instantiated + started during venue boot on a single thread and
/// `findAll()` is called after that. Callbacks fire on the matching
/// dispatch thread via the dispatcher, not via the registry.
public final class MdSbePluginRegistry {

    private static final Logger LOG = LoggerFactory.getLogger(MdSbePluginRegistry.class);

    private final List<MdSbeFormatPlugin> formatPlugins;
    private final List<MdSbeControlPlane> controlPlanes;
    private final Map<String, MdSbeFormatPlugin> byFormatKey;
    private final Map<String, Long> loadDurationNanosByFormatId = new HashMap<>();
    private final AtomicBoolean started = new AtomicBoolean(false);

    /// Discovers plugins purely via `ServiceLoader`. Used by tests that
    /// want no merged extras.
    public MdSbePluginRegistry() {
        this(Collections.emptyList(), Collections.emptyList());
    }

    /// Discovers plugins via `ServiceLoader` and merges in the supplied
    /// explicit lists. The Spring bridge passes the in-tree default
    /// plugin instances here so they get DI'd by Spring. Validation
    /// (Rule PLG-3) is applied to the merged set.
    ///
    /// @param explicitFormatPlugins additional format plugins to register
    /// @param explicitControlPlanes additional control planes to register
    public MdSbePluginRegistry(final List<MdSbeFormatPlugin> explicitFormatPlugins,
                             final List<MdSbeControlPlane> explicitControlPlanes) {
        List<MdSbeFormatPlugin> discovered = loadAll(MdSbeFormatPlugin.class);
        List<MdSbeControlPlane> discoveredCp = loadAll(MdSbeControlPlane.class);
        this.formatPlugins = mergeUnique(discovered, explicitFormatPlugins,
                MdSbeFormatPlugin.class.getSimpleName());
        this.controlPlanes = mergeUniqueControlPlanes(discoveredCp, explicitControlPlanes);
        this.byFormatKey = validateUniqueKeys(formatPlugins);
        LOG.info("MD plugin registry initialised: format-plugins={}, control-planes={}",
                formatPlugins.size(), controlPlanes.size());
        for (final MdSbeFormatPlugin p : formatPlugins) {
            LOG.info("  format-plugin: {} v{} channels={}",
                    p.formatId(), p.schemaVersion(),
                    p.channels().stream().map(MdSbeChannelBinding::channelName).toList());
        }
        for (final MdSbeControlPlane cp : controlPlanes) {
            LOG.info("  control-plane: {}", cp.name());
        }
    }

    /// Starts all registered plugins + control planes. Failures of
    /// individual plugins are caught, logged, and do not block the
    /// rest (Rule PLG-6).
    public void start() {
        if (!started.compareAndSet(false, true)) {
            return;
        }
        for (final MdSbeFormatPlugin p : formatPlugins) {
            final long t0 = System.nanoTime();
            try {
                p.start();
                loadDurationNanosByFormatId.put(p.formatId(), System.nanoTime() - t0);
                LOG.info("MD plugin started: {} v{}", p.formatId(), p.schemaVersion());
            } catch (final Exception e) {
                LOG.warn("MD plugin {} v{} failed to start; dropping from active set",
                        p.formatId(), p.schemaVersion(), e);
                byFormatKey.remove(keyOf(p.formatId(), p.schemaVersion()));
            }
        }
        for (final MdSbeControlPlane cp : controlPlanes) {
            try {
                cp.start();
                LOG.info("MD control-plane started: {}", cp.name());
            } catch (final Exception e) {
                LOG.warn("MD control-plane {} failed to start", cp.name(), e);
            }
        }
    }

    /// Stops all plugins + control planes. Safe to call from a
    /// shutdown hook; individual stop() failures are caught.
    public void stop() {
        if (!started.compareAndSet(true, false)) {
            return;
        }
        for (final MdSbeControlPlane cp : controlPlanes) {
            try {
                cp.stop();
            } catch (final Exception e) {
                LOG.warn("MD control-plane {} stop() failed", cp.name(), e);
            }
        }
        for (final MdSbeFormatPlugin p : formatPlugins) {
            try {
                p.stop();
            } catch (final Exception e) {
                LOG.warn("MD plugin {} v{} stop() failed",
                        p.formatId(), p.schemaVersion(), e);
            }
        }
    }

    /// All currently-active format plugins. Order matches discovery +
    /// explicit-merge order.
    ///
    /// @return the list of active format plugins in discovery order
    public List<MdSbeFormatPlugin> formatPlugins() {
        return new ArrayList<>(byFormatKey.values());
    }

    /// All currently-active control planes.
    ///
    /// @return an unmodifiable view of the active control planes
    public List<MdSbeControlPlane> controlPlanes() {
        return Collections.unmodifiableList(controlPlanes);
    }

    /// Looks up a specific plugin by `(formatId, schemaVersion)`. Used
    /// by the control plane when handling a subscribe request that
    /// specifies a target format.
    ///
    /// @param formatId      the plugin's `formatId`
    /// @param schemaVersion the plugin's `schemaVersion`
    /// @return the plugin, or null if no plugin with that key is registered
    public @Nullable MdSbeFormatPlugin lookup(final String formatId, final int schemaVersion) {
        return byFormatKey.get(keyOf(formatId, schemaVersion));
    }

    /// Returns the time spent in `start()` for the named plugin, in
    /// nanoseconds. Returns `0L` if the plugin was not loaded or has not
    /// been started. Used by the actuator info contributor to surface
    /// per-plugin boot cost.
    ///
    /// @param formatId the plugin's `formatId`
    /// @return the start-call duration in nanoseconds, or `0L` if absent
    public long loadDurationNanos(final String formatId) {
        final Long v = loadDurationNanosByFormatId.get(formatId);
        return v == null ? 0L : v;
    }

    // ----------------- internals ---------------------------------------

    private static <T> List<T> loadAll(final Class<T> cls) {
        List<T> out = new ArrayList<>();
        for (final T impl : ServiceLoader.load(cls)) {
            out.add(impl);
        }
        return out;
    }

    private static List<MdSbeFormatPlugin> mergeUnique(
            final List<MdSbeFormatPlugin> discovered,
            final List<MdSbeFormatPlugin> explicits,
            final String typeName) {
        List<MdSbeFormatPlugin> merged = new ArrayList<>(discovered.size() + explicits.size());
        merged.addAll(discovered);
        // Merge explicits, skipping any whose (formatId, schemaVersion) is
        // already present via ServiceLoader. This lets the Spring bridge
        // register the in-tree default plugin defensively without causing
        // a Rule PLG-3 boot failure when ServiceLoader also discovers it.
        for (final MdSbeFormatPlugin extra : explicits) {
            String k = keyOf(extra.formatId(), extra.schemaVersion());
            boolean already = false;
            for (final MdSbeFormatPlugin d : discovered) {
                if (keyOf(d.formatId(), d.schemaVersion()).equals(k)) {
                    already = true;
                    break;
                }
            }
            if (!already) {
                merged.add(extra);
            }
        }
        if (merged.isEmpty()) {
            LOG.info("No {} discovered via ServiceLoader or explicit merge", typeName);
        }
        return merged;
    }

    private static List<MdSbeControlPlane> mergeUniqueControlPlanes(
            final List<MdSbeControlPlane> discovered,
            final List<MdSbeControlPlane> explicits) {
        List<MdSbeControlPlane> merged = new ArrayList<>(discovered.size() + explicits.size());
        merged.addAll(discovered);
        Set<String> discoveredNames = new HashSet<>();
        for (final MdSbeControlPlane d : discovered) {
            discoveredNames.add(d.name());
        }
        for (final MdSbeControlPlane extra : explicits) {
            if (!discoveredNames.contains(extra.name())) {
                merged.add(extra);
            }
        }
        return merged;
    }

    private static Map<String, MdSbeFormatPlugin> validateUniqueKeys(
            final List<MdSbeFormatPlugin> plugins) {
        Map<String, MdSbeFormatPlugin> map = new HashMap<>();
        for (final MdSbeFormatPlugin p : plugins) {
            String key = keyOf(p.formatId(), p.schemaVersion());
            MdSbeFormatPlugin prior = map.put(key, p);
            if (prior != null) {
                throw new MdSbePluginException(
                        "Duplicate MD format plugin (formatId, schemaVersion)=" + key
                        + " — both " + prior.getClass().getName() + " and "
                        + p.getClass().getName() + " claim it. "
                        + "Per Rule PLG-3, plugin keys must be unique. "
                        + "Remove one or change its (formatId, schemaVersion).");
            }
        }
        return map;
    }

    private static String keyOf(final String formatId, final int schemaVersion) {
        return formatId + ":v" + schemaVersion;
    }

    /// Test-only stream of all loaded plugins as a single stream.
    Stream<MdSbeFormatPlugin> formatPluginStream() {
        return byFormatKey.values().stream();
    }
}
