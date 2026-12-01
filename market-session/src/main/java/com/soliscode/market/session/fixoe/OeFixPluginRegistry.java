/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixoe;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Document;

import com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin;
import com.soliscode.market.api.fixoe.spi.OePluginManifest;
import com.soliscode.market.api.fixoe.spi.OeStartupContext;

/// Boot-time registry of order-entry FIX dialect plugins (F-040 / ADR-036), the
/// session-layer analogue of `MdFixPluginRegistry`. Plugins are discovered via
/// `ServiceLoader` (in `OeFixConfiguration`), filtered by enablement, and handed
/// here. [#start()] validates identity + manifest + dictionary, wraps each plugin
/// in a [SafeOePluginProxy], starts it, and assigns a dense index; lookups bind a
/// session's `formatId` to its plugin.
///
/// **Fail-fast boot (Rule DEP-3).** A duplicate `(formatId, schemaVersion)`, a
/// FIXT.1.1 manifest without `applVerId`, a malformed dictionary, or a plugin
/// throwing from `start()` aborts boot — the venue does not start.
public final class OeFixPluginRegistry {

    private static final String FIXT_1_1 = "FIXT.1.1";

    private final Logger log = LoggerFactory.getLogger(OeFixPluginRegistry.class);

    private final List<OeFixFormatPlugin> rawPlugins;
    private final OeFixFormatPlugin rawDropCopyPlugin;
    private final SafeOePluginProxy dropCopyPlugin;
    private boolean dropCopyStarted;
    private final Map<String, Map<String, String>> pluginConfigByFormatId;

    private final List<OeFixFormatPlugin> proxies = new ArrayList<>();
    private final Map<String, Integer> formatIdToIndex = new HashMap<>();
    private final Map<String, OeFixFormatPlugin> byFormatId = new HashMap<>();
    private final List<OePluginManifest> manifests = new ArrayList<>();
    private boolean started;

    /// Creates the registry over the enabled plugins.
    ///
    /// @param rawPluginsArg             the discovered + enabled plugins, in load order
    /// @param pluginConfigByFormatIdArg per-plugin opaque config (`market.oe-fix.plugins.<id>.config.*`)
    /// @param dropCopyPluginArg T-0182: drop copy's own FIX 4.4 dialect, an instance of its own. It is
    ///        not one of the loaded plugins, so no Logon is bound to it and the settings cannot turn it
    ///        off. It has no plugin settings, and starts and stops with the others.
    public OeFixPluginRegistry(final List<OeFixFormatPlugin> rawPluginsArg,
                               final Map<String, Map<String, String>> pluginConfigByFormatIdArg,
                               final OeFixFormatPlugin dropCopyPluginArg) {
        this.rawDropCopyPlugin = dropCopyPluginArg;
        this.dropCopyPlugin = new SafeOePluginProxy(dropCopyPluginArg);
        this.rawPlugins = List.copyOf(rawPluginsArg);
        this.pluginConfigByFormatId = Map.copyOf(pluginConfigByFormatIdArg);
    }

    /// Validates and starts every plugin in load order. Must be called once before
    /// any lookup. Aborts boot on any validation or `start()` failure.
    public synchronized void start() {
        if (started) {
            return;
        }
        validateUniqueness();
        // Validate every plugin before starting any, so an invalid one never leaves others running.
        rawPlugins.forEach(this::validate);
        validate(rawDropCopyPlugin);
        for (final OeFixFormatPlugin plugin : rawPlugins) {
            final OePluginManifest manifest = plugin.manifest();

            final SafeOePluginProxy proxy = new SafeOePluginProxy(plugin);
            final Map<String, String> config =
                    pluginConfigByFormatId.getOrDefault(manifest.formatId(), Map.of());
            start(proxy, config);

            final int index = proxies.size();
            proxies.add(proxy);
            formatIdToIndex.put(manifest.formatId(), index);
            byFormatId.put(manifest.formatId(), proxy);
            manifests.add(manifest);
            log.info("Loaded OE FIX plugin '{}' v{} (beginString={}, index={})",
                    manifest.formatId(), manifest.schemaVersion(), manifest.beginString(), index);
        }
        start(dropCopyPlugin, Map.of());
        dropCopyStarted = true;
        started = true;
    }

    private void validate(final OeFixFormatPlugin plugin) {
        final OePluginManifest manifest = plugin.manifest();
        validateManifest(manifest);
        validateDictionaryWellFormed(plugin, manifest.formatId());
        validateThrottleExtension(plugin, manifest.formatId());
    }

    private void start(final SafeOePluginProxy proxy, final Map<String, String> config) {
        final String formatId = proxy.manifest().formatId();
        try {
            proxy.start(new StartupContextImpl(formatId, config));
        } catch (final Exception e) {
            // Rule DEP-3: boot fails; plugins already started are stopped, best effort.
            stop();
            throw new IllegalStateException(
                    "oe-fix plugin '" + formatId + "' threw on start(): "
                            + e.getClass().getName() + ": " + e.getMessage(), e);
        }
    }

    /// Stops every plugin (best-effort), in load order, and then drop copy's.
    public synchronized void stop() {
        proxies.forEach(this::stop);
        if (dropCopyStarted) {
            stop(dropCopyPlugin);
        }
    }

    private void stop(final OeFixFormatPlugin proxy) {
        try {
            proxy.stop();
        } catch (final Exception e) {
            log.warn("oe-fix plugin '{}' threw on stop()", proxy.manifest().formatId(), e);
        }
    }

    /// Returns drop copy's own dialect (T-0182), which no lookup by format id or index finds.
    ///
    /// @return the plugin's proxy
    public OeFixFormatPlugin dropCopyPlugin() {
        return dropCopyPlugin;
    }

    /// Returns the plugin (proxy) bound to the given `formatId`.
    ///
    /// @param formatId the dialect format id
    /// @return the plugin proxy
    /// @throws IllegalArgumentException if no plugin is loaded for `formatId`
    public OeFixFormatPlugin pluginByFormatId(final String formatId) {
        final OeFixFormatPlugin p = byFormatId.get(formatId);
        if (p == null) {
            throw new IllegalArgumentException("No OE FIX plugin loaded for formatId: " + formatId);
        }
        return p;
    }

    /// Returns the dense index of the plugin for `formatId`.
    ///
    /// @param formatId the dialect format id
    /// @return the dense index in `[0, loadedManifests().size())`
    /// @throws IllegalArgumentException if no plugin is loaded for `formatId`
    public int pluginIndex(final String formatId) {
        final Integer idx = formatIdToIndex.get(formatId);
        if (idx == null) {
            throw new IllegalArgumentException("No OE FIX plugin loaded for formatId: " + formatId);
        }
        return idx;
    }

    /// Returns the plugin (proxy) at the given dense index.
    ///
    /// @param index the dense index
    /// @return the plugin proxy
    public OeFixFormatPlugin pluginAtIndex(final int index) {
        return proxies.get(index);
    }

    /// Returns the loaded plugin manifests, in load order.
    ///
    /// @return an unmodifiable view of the loaded manifests
    public Collection<OePluginManifest> loadedManifests() {
        return List.copyOf(manifests);
    }

    /// Returns the set of loaded `formatId`s.
    ///
    /// @return an unmodifiable set of loaded format ids
    public Set<String> knownFormatIds() {
        return Set.copyOf(byFormatId.keySet());
    }

    /// Rejects two plugins with the same format id. Rule OEP-3 makes `(formatId, schemaVersion)`
    /// the identity, but a session binds to a dialect by format id alone, so a second schema
    /// version of a loaded format would silently replace the first: both cases fail boot.
    private void validateUniqueness() {
        final Map<String, OeFixFormatPlugin> seen = new HashMap<>();
        for (final OeFixFormatPlugin plugin : rawPlugins) {
            final OePluginManifest m = plugin.manifest();
            final OeFixFormatPlugin prior = seen.put(m.formatId(), plugin);
            if (prior != null) {
                throw new IllegalStateException(
                        "Duplicate OE FIX plugin formatId '" + m.formatId() + "' declared by both "
                                + prior.getClass().getName() + " (schemaVersion "
                                + prior.manifest().schemaVersion() + ") and " + plugin.getClass().getName()
                                + " (schemaVersion " + m.schemaVersion() + ")");
            }
        }
    }

    private static void validateManifest(final OePluginManifest m) {
        if (FIXT_1_1.equals(m.beginString()) && m.applVerId().isEmpty()) {
            throw new IllegalStateException(
                    "OE FIX plugin '" + m.formatId() + "' declares beginString=FIXT.1.1 but no applVerId");
        }
        if (!FIXT_1_1.equals(m.beginString()) && m.applVerId().isPresent()) {
            throw new IllegalStateException(
                    "OE FIX plugin '" + m.formatId() + "' declares applVerId for a non-FIXT beginString "
                            + m.beginString());
        }
    }

    /// Rule CAP-3: what a plugin says of its throttle extension is what it has. The plugin itself is
    /// asked, before its proxy is made.
    private static void validateThrottleExtension(final OeFixFormatPlugin plugin, final String formatId) {
        final boolean declared = plugin.capabilities().throttleExtension();
        final boolean provided = plugin.throttleExtension() != null;
        if (declared != provided) {
            throw new IllegalStateException("Start-up refused. Plugin " + formatId
                    + " says its throttle extension is " + (declared ? "on" : "off") + ", but it "
                    + (provided ? "provides one." : "does not provide one."));
        }
    }

    private void validateDictionaryWellFormed(final OeFixFormatPlugin plugin, final String formatId) {
        try (InputStream in = plugin.dictionarySource()) {
            if (in == null) {
                throw new IllegalStateException(
                        "OE FIX plugin '" + formatId + "' returned a null dictionarySource()");
            }
            final DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
            dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            dbf.setNamespaceAware(false);
            dbf.setExpandEntityReferences(false);
            final DocumentBuilder builder = dbf.newDocumentBuilder();
            final Document doc = builder.parse(in);
            final String root = doc.getDocumentElement().getNodeName();
            if (!"fix".equals(root)) {
                throw new IllegalStateException(
                        "OE FIX plugin '" + formatId + "' dictionary root is <" + root + ">, expected <fix>");
            }
        } catch (final IllegalStateException e) {
            throw e;
        } catch (final Exception e) {
            throw new IllegalStateException(
                    "OE FIX plugin '" + formatId + "' has a malformed dictionary: "
                            + e.getClass().getName() + ": " + e.getMessage(), e);
        }
    }

    private record StartupContextImpl(String formatId, Map<String, String> pluginConfig)
            implements OeStartupContext {
        private StartupContextImpl {
            pluginConfig = new LinkedHashMap<>(pluginConfig);
        }
    }
}
