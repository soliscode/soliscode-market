/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.plugin;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/// Wires the [PluginClassLoader] from `market.plugins.directory` (T-0413, ADR 051 §3).
/// `OeFixConfiguration` and `MdFixConfiguration` import it, so it is in every process that builds
/// a plugin registry, the market-data relay process included; it enables [PluginsProperties]
/// itself because the relay lists its configuration-properties classes explicitly.
///
/// Thread safety: Spring calls the bean method once, on the start-up thread.
@Configuration
@EnableConfigurationProperties(PluginsProperties.class)
public class PluginClassLoaderConfiguration {

    /// Creates the configuration.
    public PluginClassLoaderConfiguration() {
    }

    /// Opens the plugin class loader; Spring closes it after the plugin registries, which depend
    /// on it, have stopped.
    ///
    /// The venue's class loader is the start-up thread's context class loader, which discovery used
    /// before T-0413 (`ServiceLoader.load(type)`), so an embedding that puts plugins on it still has
    /// them found; without one, this configuration's own.
    ///
    /// @param properties the `market.plugins` settings
    /// @return the plugin class loader
    @Bean(destroyMethod = "close")
    public PluginClassLoader pluginClassLoader(final PluginsProperties properties) {
        ClassLoader context = Thread.currentThread().getContextClassLoader();
        return PluginClassLoader.open(properties.directoryPath(),
                context != null ? context : PluginClassLoaderConfiguration.class.getClassLoader());
    }
}
