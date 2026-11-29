/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.plugin;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.Iterator;
import java.util.List;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.function.Function;
import java.util.function.Predicate;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.plugin.PluginApiVersion;

/// Discovers the plugins of one plugin interface through the [PluginClassLoader] (T-0413, ADR 051):
/// those on the venue's class path and those in its plugin directory.
///
/// Every provider found is instantiated and its format id read; one its settings switch off goes no
/// further. Each enabled plugin's declared version is checked by [PluginApiCompatibility]. A
/// provider that does not link against the venue's plugin API (it refers to a type or method the
/// venue lacks) refuses start-up, naming the plugin directory's jars and the venue's version.
///
/// Thread safety: stateless; called on the start-up thread.
public final class PluginDiscovery {

    private static final Logger LOG = LoggerFactory.getLogger(PluginDiscovery.class);

    private PluginDiscovery() {
    }

    /// Discovers the enabled plugins of an interface.
    ///
    /// @param <P> the plugin interface
    /// @param type the plugin interface
    /// @param plugins the plugin class loader
    /// @param formatIdOf reads a plugin's format id (from its manifest)
    /// @param versionOf reads the plugin API version a plugin declares
    /// @param enabled whether the settings enable a format id
    /// @return the enabled plugins, in discovery order
    /// @throws IllegalStateException if a plugin does not link or declares an incompatible version
    ///         (start-up fails)
    public static <P> List<P> discover(final Class<P> type, final PluginClassLoader plugins,
            final Function<P, String> formatIdOf, final Function<P, String> versionOf,
            final Predicate<String> enabled) {
        List<P> result = new ArrayList<>();
        Iterator<P> providers = ServiceLoader.load(type, plugins.loader()).iterator();
        while (true) {
            P plugin;
            try {
                if (!providers.hasNext()) {
                    return result;
                }
                plugin = providers.next();
            } catch (final ServiceConfigurationError | LinkageError e) {
                throw notLinked(type, plugins, e);
            }
            String formatId;
            try {
                formatId = formatIdOf.apply(plugin);
            } catch (final LinkageError e) {
                throw notLinked(type, plugin, e);
            }
            if (!enabled.test(formatId)) {
                LOG.info("{} plugin '{}' is disabled by configuration", type.getSimpleName(), formatId);
                continue;
            }
            String declared;
            try {
                declared = versionOf.apply(plugin);
            } catch (final LinkageError e) {
                throw notLinked(type, plugin, e);
            }
            PluginApiCompatibility.check(formatId, plugin.getClass(), declared);
            boolean fromDirectory = plugins.fromDirectory(plugin.getClass());
            LOG.info("{} plugin '{}' loaded from {}, built against plugin API {}", type.getSimpleName(),
                    formatId, PluginApiCompatibility.jarOf(plugin.getClass()), declared);
            if (fromDirectory && PluginApiVersion.BASELINE.equals(declared)) {
                LOG.warn("{} plugin '{}' from the plugin directory declares plugin API {}: built against market-api"
                        + " 0.1.35 or earlier, or a later plugin that does not override pluginApiVersion() (ADR 051)",
                        type.getSimpleName(), formatId, declared);
            }
            result.add(plugin);
        }
    }

    /// A plugin that was instantiated but does not link: named by its class and its jar.
    private static IllegalStateException notLinked(final Class<?> type, final Object plugin, final LinkageError e) {
        return new IllegalStateException("The " + type.getSimpleName() + " plugin " + plugin.getClass().getName()
                + " (" + PluginApiCompatibility.jarOf(plugin.getClass()) + ") does not load against this venue's"
                + " plugin API " + PluginApiVersion.CURRENT + " (" + e + "); start-up refused", e);
    }

    /// A provider that could not be instantiated: named by the service files (class path or plugin
    /// directory) that list a provider `ServiceLoader`'s error names, and by every directory jar.
    private static IllegalStateException notLinked(final Class<?> type, final PluginClassLoader plugins,
            final Throwable e) {
        return new IllegalStateException("A " + type.getSimpleName() + " plugin does not load against this venue's"
                + " plugin API " + PluginApiVersion.CURRENT + " (" + e + "); declared in " + declaring(type, plugins, e)
                + "; plugin directory jars: " + plugins.jars() + "; start-up refused", e);
    }

    /// The service files that list a provider class the error names.
    private static List<String> declaring(final Class<?> type, final PluginClassLoader plugins, final Throwable e) {
        String error = String.valueOf(e);
        List<String> files = new ArrayList<>();
        try {
            Enumeration<URL> urls = plugins.loader().getResources("META-INF/services/" + type.getName());
            while (urls.hasMoreElements()) {
                URLConnection connection = urls.nextElement().openConnection();
                // Not cached: a cached jar would stay open after the plugin class loader is closed.
                connection.setUseCaches(false);
                try (InputStream in = connection.getInputStream()) {
                    for (final String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().toList()) {
                        String provider = line.replaceFirst("#.*", "").trim();
                        if (!provider.isEmpty() && error.contains(provider)) {
                            files.add(connection.getURL().toString());
                            break;
                        }
                    }
                }
            }
        } catch (final IOException ignored) {
            // Only for the message: what was found so far is given.
        }
        return files;
    }
}
