/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin;
import com.soliscode.market.app.plugin.PluginClassLoader;
import com.soliscode.market.app.plugin.PluginClassLoaderConfiguration;
import com.soliscode.market.app.plugin.PluginDiscovery;
import com.soliscode.market.session.OeOutboundSender;
import com.soliscode.market.session.fixoe.OeFixPluginRegistry;

/// Wires the pluggable order-entry FIX dialects (F-040 / ADR-036): discovers the dialect
/// plugins on the classpath, validates and starts them, and publishes the default dialect and
/// its outbound sender to the session layer.
///
/// **Discovery (Rules OEP-2 / DEP-1).** Every plugin, the in-tree `fix.4.4.oe.standard`
/// included, comes from `ServiceLoader`; a plugin disabled under
/// `market.oe-fix.plugins.<formatId>` is left out.
///
/// **Fail-fast boot (Rule DEP-3).** The registry rejects a duplicate format id, a FIXT.1.1
/// dialect with no application version, a malformed dictionary and a plugin that fails to
/// start; this configuration also rejects a `default-dialect` or a `dialects` entry that names
/// no loaded plugin. Any of these stops the application before a session is accepted.
///
/// Until per-session negotiation lands (T-0181), every order-entry session uses the default
/// dialect; `dialects` is validated here and consumed there.
///
/// Thread safety: Spring calls the bean methods once, on the startup thread.
@Configuration
@EnableConfigurationProperties(OeFixProperties.class)
@Import(PluginClassLoaderConfiguration.class)
@ConditionalOnProperty(name = "market.oe-fix.enabled", havingValue = "true", matchIfMissing = true)
public class OeFixConfiguration {

    /// Creates the configuration.
    public OeFixConfiguration() {
    }

    /// Builds and starts the order-entry dialect registry.
    ///
    /// @param properties the `market.oe-fix` settings
    /// @param pluginClassLoader the class path and the plugin directory (T-0413)
    /// @return the started registry
    /// @throws IllegalStateException if a plugin or the configuration is invalid (boot fails)
    @Bean(destroyMethod = "stop")
    public OeFixPluginRegistry oeFixPluginRegistry(final OeFixProperties properties,
                                                   final PluginClassLoader pluginClassLoader) {
        List<OeFixFormatPlugin> plugins = PluginDiscovery.discover(OeFixFormatPlugin.class, pluginClassLoader,
                p -> p.manifest().formatId(), OeFixFormatPlugin::pluginApiVersion, properties::isPluginEnabled);
        Map<String, Map<String, String>> pluginConfig = new HashMap<>();
        for (final OeFixFormatPlugin plugin : plugins) {
            String formatId = plugin.manifest().formatId();
            pluginConfig.put(formatId, properties.pluginConfig(formatId));
        }
        OeFixPluginRegistry registry = new OeFixPluginRegistry(plugins, pluginConfig);
        registry.start();
        try {
            validateBindings(properties, registry);
        } catch (final IllegalStateException e) {
            registry.stop();
            throw e;
        }
        return registry;
    }

    /// Returns the dialect every order-entry session uses until per-session negotiation
    /// (T-0181): `market.oe-fix.default-dialect`.
    ///
    /// @param registry the started registry
    /// @param properties the `market.oe-fix` settings
    /// @return the default dialect's plugin
    @Bean
    public OeFixFormatPlugin defaultOeFixPlugin(final OeFixPluginRegistry registry,
                                                final OeFixProperties properties) {
        return registry.pluginByFormatId(properties.defaultDialect());
    }

    /// Returns the sender that encodes (through the default dialect), frames and sends the
    /// order-entry application messages.
    ///
    /// @param defaultOeFixPlugin the default dialect's plugin
    /// @return the outbound sender
    @Bean
    public OeOutboundSender oeOutboundSender(final OeFixFormatPlugin defaultOeFixPlugin) {
        return new OeOutboundSender(defaultOeFixPlugin);
    }

    private static void validateBindings(final OeFixProperties properties, final OeFixPluginRegistry registry) {
        if (!registry.knownFormatIds().contains(properties.defaultDialect())) {
            throw new IllegalStateException("market.oe-fix.default-dialect '" + properties.defaultDialect()
                    + "' names no loaded order-entry dialect plugin; loaded: " + registry.knownFormatIds());
        }
        properties.dialects().forEach((senderCompId, formatId) -> {
            if (!registry.knownFormatIds().contains(formatId)) {
                throw new IllegalStateException("market.oe-fix.dialects." + senderCompId + " = '" + formatId
                        + "' names no loaded order-entry dialect plugin; loaded: " + registry.knownFormatIds());
            }
        });
    }
}
