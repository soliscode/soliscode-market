/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.xml.sax.SAXException;

import com.soliscode.market.api.fixmd.spi.MdFixFormatPlugin;
import com.soliscode.market.api.fixmd.spi.PluginManifest;
import com.soliscode.market.marketdata.fixmd.admin.AdminEventPool;
import com.soliscode.market.marketdata.fixmd.admin.AdminEventQueue;
import com.soliscode.market.marketdata.fixmd.admin.AdminEventWriterThread;
import com.soliscode.market.marketdata.fixmd.metrics.MdFixMetrics;

/// Catalogue of loaded FIX market-data plugins.
///
/// Responsibilities:
///   - boot-time identity validation (FMP-3 uniqueness of `(formatId, schemaVersion)`);
///   - overlay resolution (EXT-2 base-existence — DIA-7 enforcement lives in
///     configuration validators);
///   - dictionary merging via [DictionaryMerger] + boot-time XML
///     well-formedness validation (Decision 8 — historical: was a
///     `QuickFIX/J DataDictionary` parse; T-0122 swapped it for
///     [DocumentBuilder] so QFJ stays off the F-038 plugin SPI surface);
///   - wrapping every plugin in a [SafePluginProxy];
///   - sequential lifecycle (`start` / `stop`) in load order.
///
/// Single-threaded during boot. After [#start()] returns the registry is read-only
/// and accessed by [MdFixEventDispatcher], `MarketDataAcceptor`, and actuator
/// contributors.
public final class MdFixPluginRegistry {

    private final Logger log = LoggerFactory.getLogger(MdFixPluginRegistry.class);

    private final List<MdFixFormatPlugin> rawPlugins;
    private final DictionaryMerger merger;
    private final MdFixMetrics metrics;
    private final AdminEventQueue adminQueue;
    private final AdminEventWriterThread adminWriter;
    private final RegistryConfig config;

    private final List<SafePluginProxy> proxies = new ArrayList<>();
    private final Map<String, SafePluginProxy> byFormatId = new HashMap<>();
    private final Map<String, MergedFixDictionaryImpl> dictByFormatId = new HashMap<>();
    private final Map<String, Integer> formatIdToIndex = new HashMap<>();
    private final List<Long> loadDurationsNanos = new ArrayList<>();
    private final List<PluginManifest> manifests = new ArrayList<>();

    private boolean started;

    /// Creates a registry over the discovered FIX format plugins.
    ///
    /// @param plugins        the raw plugin instances to load
    /// @param mergerArg       the dictionary merger
    /// @param metricsArg      the metrics holder
    /// @param adminQueueArg   the admin-event queue for degrade/error notifications
    /// @param adminWriterArg  the admin-event writer thread
    /// @param configArg       the registry configuration
    public MdFixPluginRegistry(
            final List<MdFixFormatPlugin> plugins,
            final DictionaryMerger mergerArg,
            final MdFixMetrics metricsArg,
            final AdminEventQueue adminQueueArg,
            final AdminEventWriterThread adminWriterArg,
            final RegistryConfig configArg) {
        this.rawPlugins = List.copyOf(Objects.requireNonNull(plugins, "plugins"));
        this.merger = Objects.requireNonNull(mergerArg, "merger");
        this.metrics = Objects.requireNonNull(metricsArg, "metrics");
        this.adminQueue = Objects.requireNonNull(adminQueueArg, "adminQueue");
        this.adminWriter = Objects.requireNonNull(adminWriterArg, "adminWriter");
        this.config = Objects.requireNonNull(configArg, "config");
    }

    /// Executes the boot sequence: validate identity, merge dictionaries, wrap
    /// plugins, call `start` in load order. Throws on any rule violation.
    public void start() {
        if (started) {
            throw new IllegalStateException("MdFixPluginRegistry already started");
        }
        validateUniqueness();

        final Map<String, MergedDictionaryXml> mergedByFormat = mergeAllDictionaries();

        int index = 0;
        for (final MdFixFormatPlugin plugin : rawPlugins) {
            final PluginManifest mf = plugin.manifest();
            final long t0 = System.nanoTime();

            final MergedDictionaryXml mergedForPlugin = mergedByFormat.get(mf.formatId());
            if (mergedForPlugin == null) {
                throw new IllegalStateException(
                        "No merged dictionary for plugin '" + mf.formatId() + "' (internal error)");
            }
            final MergedFixDictionaryImpl effective = wrapDictionary(mergedForPlugin);
            dictByFormatId.put(mf.formatId(), effective);

            final AdminEventPool pool = new AdminEventPool(config.adminEventPoolCapacity());
            adminWriter.registerPool(mf.formatId(), pool);

            final SafePluginProxy proxy = new SafePluginProxy(
                    plugin,
                    mf,
                    config.consecutiveFailures(),
                    config.windowNanos(),
                    metrics,
                    adminQueue,
                    pool,
                    System::nanoTime);

            final Optional<MdFixFormatPlugin> base = resolveBase(mf);
            final StartupContextImpl ctx = new StartupContextImpl(
                    base.orElse(null),
                    config.pluginConfig(mf.formatId()),
                    effective);
            try {
                proxy.start(ctx);
            } catch (final Exception ex) {
                throw new IllegalStateException(
                        "Plugin '" + mf.formatId() + "' failed to start", ex);
            }

            proxies.add(proxy);
            byFormatId.put(mf.formatId(), proxy);
            formatIdToIndex.put(mf.formatId(), index);
            loadDurationsNanos.add(System.nanoTime() - t0);
            manifests.add(mf);
            log.info("Loaded FIX MD plugin '{}' v{} (beginString={})",
                    mf.formatId(), mf.schemaVersion(), mf.beginString());
            index++;
        }
        started = true;
    }

    /// Shuts down plugins in load order. Best-effort — exceptions are logged but
    /// never re-thrown.
    public void stop() {
        for (final SafePluginProxy p : proxies) {
            try {
                p.stop();
            } catch (final Exception ex) {
                log.warn("Plugin '{}' threw on stop", p.manifest().formatId(), ex);
            }
        }
    }

    /// Returns the loaded plugin for the given `formatId`.
    ///
    /// @param formatId the plugin's format id
    /// @return the plugin registered under `formatId`
    /// @throws IllegalArgumentException if no plugin is loaded for `formatId`
    public MdFixFormatPlugin pluginByFormatId(final String formatId) {
        final SafePluginProxy p = byFormatId.get(formatId);
        if (p == null) {
            throw new IllegalArgumentException("No plugin loaded for formatId='" + formatId + "'");
        }
        return p;
    }

    /// Returns the merged effective dictionary for the given `formatId`.
    ///
    /// @param formatId the plugin's format id
    /// @return the merged FIX dictionary registered under `formatId`
    /// @throws IllegalArgumentException if no dictionary is loaded for `formatId`
    public MergedFixDictionaryImpl effectiveDictionary(final String formatId) {
        final MergedFixDictionaryImpl d = dictByFormatId.get(formatId);
        if (d == null) {
            throw new IllegalArgumentException("No dictionary loaded for formatId='" + formatId + "'");
        }
        return d;
    }

    // T-0122: `qfjDictionary(String)` accessor retired. The pre-T-0121 caller
    // was `MarketDataFIXAcceptor.onLogon` (`Session.setDataDictionary`); T-0121
    // Wave 4b deleted that acceptor. Grep confirmed zero remaining callers
    // before this removal.

    /// Returns the manifests of all successfully loaded plugins.
    ///
    /// @return an unmodifiable view of the loaded plugin manifests
    public Collection<PluginManifest> loadedManifests() {
        return Collections.unmodifiableList(manifests);
    }

    /// Returns the plugin proxy at the given dense index.
    ///
    /// @param index the dense plugin index, in `[0, loadedManifests().size())`
    /// @return the plugin proxy
    public MdFixFormatPlugin pluginAtIndex(final int index) {
        if (index < 0 || index >= proxies.size()) {
            throw new IndexOutOfBoundsException(
                    "Plugin index " + index + " out of range [0, " + proxies.size() + ")");
        }
        return proxies.get(index);
    }

    /// Returns the dense index assigned to the plugin for the given `formatId`.
    ///
    /// @param formatId the plugin's format id
    /// @return the dense plugin index
    /// @throws IllegalArgumentException if no plugin is loaded for `formatId`
    public int pluginIndex(final String formatId) {
        final Integer idx = formatIdToIndex.get(formatId);
        if (idx == null) {
            throw new IllegalArgumentException("No plugin loaded for formatId='" + formatId + "'");
        }
        return idx;
    }

    /// Returns the set of format ids for all loaded plugins.
    ///
    /// @return an unmodifiable view of the known format ids
    public Set<String> knownFormatIds() {
        return Collections.unmodifiableSet(byFormatId.keySet());
    }

    /// Returns the load duration recorded for the plugin with the given `formatId`.
    ///
    /// @param formatId the plugin's format id
    /// @return the plugin load duration in nanoseconds
    public long loadDurationNanos(final String formatId) {
        return loadDurationsNanos.get(pluginIndex(formatId));
    }

    private void validateUniqueness() {
        final Set<String> seen = new HashSet<>();
        for (final MdFixFormatPlugin p : rawPlugins) {
            final PluginManifest mf = p.manifest();
            final String key = mf.formatId() + "/v" + mf.schemaVersion();
            if (!seen.add(key)) {
                throw new IllegalStateException(
                        "Duplicate plugin identity '" + key + "' (FMP-3)");
            }
        }
    }

    private Map<String, MergedDictionaryXml> mergeAllDictionaries() {
        final Map<String, MergedDictionaryXml> result = new HashMap<>();

        for (final MdFixFormatPlugin plugin : rawPlugins) {
            final PluginManifest mf = plugin.manifest();
            if (mf.extendsBase().isEmpty()) {
                try (InputStream src = plugin.dictionarySource()) {
                    result.put(mf.formatId(), merger.identity(src, mf.formatId()));
                } catch (final Exception ex) {
                    throw new IllegalStateException(
                            "Plugin '" + mf.formatId() + "' dictionarySource failed", ex);
                }
            }
        }
        for (final MdFixFormatPlugin plugin : rawPlugins) {
            final PluginManifest mf = plugin.manifest();
            if (mf.extendsBase().isPresent()) {
                final String baseFormatId = mf.extendsBase().get();
                final MergedDictionaryXml baseMerged = result.get(baseFormatId);
                if (baseMerged == null) {
                    throw new IllegalStateException(
                            "Overlay plugin '" + mf.formatId()
                                    + "' references base '" + baseFormatId
                                    + "' which is not loaded (EXT-2)");
                }
                try (InputStream baseStream = new ByteArrayInputStream(baseMerged.mergedXml());
                     InputStream overlayStream = plugin.dictionarySource()) {
                    result.put(mf.formatId(),
                            merger.merge(baseStream, overlayStream, mf.formatId(), baseFormatId));
                } catch (final Exception ex) {
                    throw new IllegalStateException(
                            "Overlay merge failed for '" + mf.formatId() + "'", ex);
                }
            }
        }
        return result;
    }

    private MergedFixDictionaryImpl wrapDictionary(final MergedDictionaryXml merged) {
        // T-0122: was `new DataDictionary(InputStream)` (QFJ) — replaced with
        // a `DocumentBuilder` well-formedness + root-element check so QFJ
        // stays off the F-038 plugin SPI surface. QFJ's parse also built a
        // typed field/message model which we never consumed (the only caller,
        // `qfjDictionary()`, has no remaining callers since T-0121 Wave 4b);
        // an XML well-formedness gate is what the plugin contract actually
        // needed — catching malformed dictionaries at boot rather than at
        // first-message-parse time. DIC-2 error code preserved.
        try {
            final DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(false);
            // Defensive XXE hardening: external entities are never required
            // for a FIX dictionary; disabling them prevents a malicious plugin
            // dictionary from triggering network fetches or local-file reads
            // during boot.
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            final DocumentBuilder builder = factory.newDocumentBuilder();
            try (InputStream stream = new ByteArrayInputStream(merged.mergedXml())) {
                final Document doc = builder.parse(stream);
                final Element root = doc.getDocumentElement();
                if (root == null || !"fix".equals(root.getTagName())) {
                    throw new IllegalStateException(
                            "Plugin '" + merged.formatId() + "' produced an invalid FIX dictionary (DIC-2):"
                                    + " expected root element <fix>, got "
                                    + (root == null ? "null" : "<" + root.getTagName() + ">"));
                }
            }
            return new MergedFixDictionaryImpl(merged);
        } catch (final ParserConfigurationException | SAXException | IOException ex) {
            throw new IllegalStateException(
                    "Plugin '" + merged.formatId() + "' produced an invalid FIX dictionary (DIC-2)", ex);
        }
    }

    private Optional<MdFixFormatPlugin> resolveBase(final PluginManifest mf) {
        if (mf.extendsBase().isEmpty()) {
            return Optional.empty();
        }
        final SafePluginProxy basePlugin = byFormatId.get(mf.extendsBase().get());
        if (basePlugin == null) {
            throw new IllegalStateException(
                    "Overlay '" + mf.formatId() + "' base '" + mf.extendsBase().get()
                            + "' must be loaded before this plugin (EXT-3)");
        }
        return Optional.of(basePlugin);
    }

    /// Boot-time configuration handed to [MdFixPluginRegistry]. Values are typically
    /// resolved from `market.md-fix.*` in `market-app`.
    ///
    /// @param consecutiveFailures      proxy failure-ring length (OBS-2 threshold)
    /// @param windowNanos              proxy sliding-window length in nanoseconds
    /// @param adminEventPoolCapacity   per-plugin admin-event pool size
    /// @param pluginConfigByFormatId   per-plugin opaque config map (`config.*`)
    public record RegistryConfig(
            int consecutiveFailures,
            long windowNanos,
            int adminEventPoolCapacity,
            Map<String, Map<String, String>> pluginConfigByFormatId) {

        /// Validates the fields and defensively copies the per-plugin config map.
        public RegistryConfig {
            if (consecutiveFailures <= 0) {
                throw new IllegalArgumentException("consecutiveFailures must be positive");
            }
            if (windowNanos <= 0L) {
                throw new IllegalArgumentException("windowNanos must be positive");
            }
            if (adminEventPoolCapacity <= 0) {
                throw new IllegalArgumentException("adminEventPoolCapacity must be positive");
            }
            pluginConfigByFormatId = Map.copyOf(
                    Objects.requireNonNull(pluginConfigByFormatId, "pluginConfigByFormatId"));
        }

        Map<String, String> pluginConfig(final String formatId) {
            return pluginConfigByFormatId.getOrDefault(formatId, Map.of());
        }
    }
}
