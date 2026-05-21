package com.soliscode.market.marketdata.fixmd;

import java.io.ByteArrayInputStream;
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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.fixmd.spi.MdFixFormatPlugin;
import com.soliscode.market.api.fixmd.spi.PluginManifest;
import com.soliscode.market.marketdata.fixmd.admin.AdminEventPool;
import com.soliscode.market.marketdata.fixmd.admin.AdminEventQueue;
import com.soliscode.market.marketdata.fixmd.admin.AdminEventWriterThread;
import com.soliscode.market.marketdata.fixmd.metrics.MdFixMetrics;

import quickfix.ConfigError;
import quickfix.DataDictionary;

/// Catalogue of loaded FIX market-data plugins.
///
/// Responsibilities:
///   - boot-time identity validation (FMP-3 uniqueness of `(formatId, schemaVersion)`);
///   - overlay resolution (EXT-2 base-existence — DIA-7 enforcement lives in
///     configuration validators);
///   - dictionary merging via [DictionaryMerger] and pre-parsed `DataDictionary`
///     instantiation (Decision 8);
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
    private final Map<String, QfjMergedFixDictionary> dictByFormatId = new HashMap<>();
    private final Map<String, Integer> formatIdToIndex = new HashMap<>();
    private final List<Long> loadDurationsNanos = new ArrayList<>();
    private final List<PluginManifest> manifests = new ArrayList<>();

    private boolean started;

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
            final QfjMergedFixDictionary effective = wrapDictionary(mergedForPlugin);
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
            } catch (Exception ex) {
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
            } catch (Exception ex) {
                log.warn("Plugin '{}' threw on stop", p.manifest().formatId(), ex);
            }
        }
    }

    public MdFixFormatPlugin pluginByFormatId(final String formatId) {
        final SafePluginProxy p = byFormatId.get(formatId);
        if (p == null) {
            throw new IllegalArgumentException("No plugin loaded for formatId='" + formatId + "'");
        }
        return p;
    }

    public QfjMergedFixDictionary effectiveDictionary(final String formatId) {
        final QfjMergedFixDictionary d = dictByFormatId.get(formatId);
        if (d == null) {
            throw new IllegalArgumentException("No dictionary loaded for formatId='" + formatId + "'");
        }
        return d;
    }

    public DataDictionary qfjDictionary(final String formatId) {
        return effectiveDictionary(formatId).qfjDictionary();
    }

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

    public int pluginIndex(final String formatId) {
        final Integer idx = formatIdToIndex.get(formatId);
        if (idx == null) {
            throw new IllegalArgumentException("No plugin loaded for formatId='" + formatId + "'");
        }
        return idx;
    }

    public Set<String> knownFormatIds() {
        return Collections.unmodifiableSet(byFormatId.keySet());
    }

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
                } catch (Exception ex) {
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
                } catch (Exception ex) {
                    throw new IllegalStateException(
                            "Overlay merge failed for '" + mf.formatId() + "'", ex);
                }
            }
        }
        return result;
    }

    private QfjMergedFixDictionary wrapDictionary(final MergedDictionaryXml merged) {
        try {
            final DataDictionary qfj = new DataDictionary(new ByteArrayInputStream(merged.mergedXml()));
            return new QfjMergedFixDictionary(merged, qfj);
        } catch (ConfigError ex) {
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
