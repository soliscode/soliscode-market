/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import com.soliscode.market.api.features.FeatureSetHolder;
import com.soliscode.market.api.features.SessionLayerFeature;
import com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin;
import com.soliscode.market.api.fixoe.spi.OePluginManifest;
import com.soliscode.market.app.plugin.PluginClassLoader;
import com.soliscode.market.app.plugin.PluginClassLoaderConfiguration;
import com.soliscode.market.app.plugin.PluginDiscovery;
import com.soliscode.market.session.OeOutboundSender;
import com.soliscode.market.session.dialect.DialectIdentity;
import com.soliscode.market.session.dialect.SessionDialectResolver;
import com.soliscode.market.session.fixoe.OeFixPluginRegistry;
import com.soliscode.market.session.fixoe.OeSessionDialects;
import com.soliscode.market.session.fixoe.OeSessionSetup;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;

import uk.co.real_logic.artio.dictionary.FixDictionary;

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
/// **Per-session dialects (T-0181, Rules NEG-1 to NEG-6).** With
/// `SessionLayerFeature.OE_DIALECT_NEGOTIATION` on at start-up, each order-entry Logon is resolved to
/// its dialect (`dialects`, else `default-dialect`) and its session decoded and encoded by it
/// ([OeSessionDialects]); off, every session uses the default dialect. The switch is read once: a
/// later reload of it is logged and takes effect at the next start.
///
/// Thread safety: Spring calls the bean methods once, on the startup thread.
@Configuration
@EnableConfigurationProperties(OeFixProperties.class)
@Import(PluginClassLoaderConfiguration.class)
@ConditionalOnProperty(name = "market.oe-fix.enabled", havingValue = "true", matchIfMissing = true)
public class OeFixConfiguration {

    /// T-0181: the `BeginString` of the order-entry engine's default session dictionary, Artio's
    /// (`lookupDefaultAcceptorfixDictionary`). [OeSessionSetup] says whether it has another.
    static final String SESSION_BEGIN_STRING = FixDictionary.of(FixDictionary.findDefault()).beginString();

    private static final Logger LOG = LoggerFactory.getLogger(OeFixConfiguration.class);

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
        OeFixPluginRegistry registry = new OeFixPluginRegistry(plugins, pluginConfig,
                new Fix44OeStandardPlugin());
        registry.start();
        try {
            validateBindings(properties, registry);
        } catch (final IllegalStateException e) {
            registry.stop();
            throw e;
        }
        return registry;
    }

    /// Returns the default dialect, `market.oe-fix.default-dialect`: the translator's until a
    /// session's message sets its own (T-0181).
    ///
    /// @param registry the started registry
    /// @param properties the `market.oe-fix` settings
    /// @return the default dialect's plugin
    @Bean
    public OeFixFormatPlugin defaultOeFixPlugin(final OeFixPluginRegistry registry,
                                                final OeFixProperties properties) {
        return registry.pluginByFormatId(properties.defaultDialect());
    }

    /// T-0182: the order-entry sessions' setup, made once. A process with session replication has one
    /// version and Artio's own key (until #491); any other has FIXT.1.1 too, and a session for each version.
    /// It asks whether the replication's archive is defined, and does not create it.
    ///
    /// @param beans the process's beans
    /// @return the setup
    @Bean
    public OeSessionSetup oeSessionSetup(final ListableBeanFactory beans) {
        boolean replication = beans.getBeanNamesForType(SessionReplicationArchive.class, true, false).length > 0;
        return replication ? OeSessionSetup.oneVersion(SESSION_BEGIN_STRING)
                : OeSessionSetup.byVersion(SESSION_BEGIN_STRING);
    }

    /// T-0181: each order-entry session's dialect, over the loaded plugins, with negotiation as the
    /// venue's feature set has it at start-up.
    ///
    /// @param registry the started registry
    /// @param properties the `market.oe-fix` settings
    /// @param features the venue's feature set
    /// @param setup the order-entry sessions' setup
    /// @return the sessions' dialects
    @Bean
    public OeSessionDialects oeSessionDialects(final OeFixPluginRegistry registry, final OeFixProperties properties,
                                               final FeatureSetHolder features, final OeSessionSetup setup) {
        boolean negotiation = features.supports(SessionLayerFeature.OE_DIALECT_NEGOTIATION);
        if (!negotiation && !properties.dialects().isEmpty()) {
            LOG.warn("market.oe-fix.dialects has {} entries but OE_DIALECT_NEGOTIATION is not in "
                    + "market.features.session-layer: every order-entry session uses {}",
                    properties.dialects().size(), properties.defaultDialect());
        }
        LOG.info("Order-entry dialect negotiation is {} (read at start-up)", negotiation ? "on" : "off");
        OeSessionDialects dialects;
        try {
            dialects = new OeSessionDialects(plugins(registry), properties.defaultDialect(),
                    resolver(registry, properties), negotiation, setup,
                    registry.dropCopyPlugin());
        } catch (final IllegalArgumentException e) {
            throw new IllegalStateException("market.oe-fix.default-dialect: " + e.getMessage(), e);
        }
        properties.dialects().forEach((compId, formatId) -> {
            OeSessionDialects.Dialect dialect = dialects.byFormatId(formatId);
            if (dialect != null && !dialects.hasSessionDictionary(dialect)) {
                LOG.warn("market.oe-fix.dialects.{} = {} has BeginString {}, which order entry does not support yet: "
                        + "its Logons are refused", compId, formatId, dialect.beginString());
            } else if (dialect != null && !dialects.canBind(dialect)) {
                LOG.warn("market.oe-fix.dialects.{} = {} has ApplVerID {}, but FIXT.1.1 order entry supports only "
                        + "ApplVerID {}: its Logons are refused", compId, formatId, dialect.applVerIdText(),
                        OeSessionSetup.FIXT_APPL_VER_ID);
            }
        });
        return dialects;
    }

    /// Returns the sender that encodes, frames and sends the order-entry application messages, each
    /// in its session's dialect.
    ///
    /// @param oeSessionDialects the sessions' dialects
    /// @param sessionBufferSize the largest message a session sends
    ///        (`market.artio.engine.session-buffer-size`)
    /// @return the outbound sender
    @Bean
    public OeOutboundSender oeOutboundSender(final OeSessionDialects oeSessionDialects,
            final @Value("${market.artio.engine.session-buffer-size:16384}") int sessionBufferSize) {
        return new OeOutboundSender(oeSessionDialects, sessionBufferSize);
    }

    /// The order-entry dialect resolver (not a bean: the market-data path's is one, of the same
    /// type), over the registry's manifests, fixed at start-up.
    static SessionDialectResolver resolver(final OeFixPluginRegistry registry, final OeFixProperties properties) {
        Map<String, DialectIdentity> identities = new HashMap<>();
        for (final OePluginManifest manifest : registry.loadedManifests()) {
            identities.put(manifest.formatId(), DialectIdentity.of(manifest));
        }
        return new SessionDialectResolver(properties.dialects(),
                formatId -> Optional.ofNullable(identities.get(formatId)), properties.defaultDialect());
    }

    private static List<OeFixFormatPlugin> plugins(final OeFixPluginRegistry registry) {
        List<OeFixFormatPlugin> plugins = new ArrayList<>();
        for (final OePluginManifest manifest : registry.loadedManifests()) {
            plugins.add(registry.pluginByFormatId(manifest.formatId()));
        }
        return plugins;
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
