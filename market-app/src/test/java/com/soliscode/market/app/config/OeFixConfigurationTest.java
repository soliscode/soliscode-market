/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import com.soliscode.market.api.features.AuxChannelFeature;
import com.soliscode.market.api.features.CrossMultilegFeature;
import com.soliscode.market.api.features.ExecInstFeature;
import com.soliscode.market.api.features.FeatureSetHolder;
import com.soliscode.market.api.features.MarketDataFeature;
import com.soliscode.market.api.features.MarketFeatureSet;
import com.soliscode.market.api.features.MassOpFeature;
import com.soliscode.market.api.features.OrderTypeFeature;
import com.soliscode.market.api.features.PegTypeFeature;
import com.soliscode.market.api.features.PostTradeFeature;
import com.soliscode.market.api.features.PreTradeFeature;
import com.soliscode.market.api.features.QuoteFeature;
import com.soliscode.market.api.features.SessionLayerFeature;
import com.soliscode.market.api.features.SideFeature;
import com.soliscode.market.api.features.TifFeature;
import com.soliscode.market.api.fixoe.spi.OeCancelRejectView;
import com.soliscode.market.api.fixoe.spi.OeCapabilities;
import com.soliscode.market.api.fixoe.spi.OeExecReportView;
import com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin;
import com.soliscode.market.api.fixoe.spi.OePluginManifest;
import com.soliscode.market.api.fixoe.spi.OeRejectView;
import com.soliscode.market.api.fixoe.spi.OeRequestSink;
import com.soliscode.market.api.fixoe.spi.OeStartupContext;
import com.soliscode.market.app.plugin.PluginClassLoader;
import com.soliscode.market.app.plugin.TestOePlugins;
import com.soliscode.market.session.OeOutboundSender;
import com.soliscode.market.session.fixoe.OeFixPluginRegistry;
import com.soliscode.market.session.fixoe.OeSessionDialects;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The `market.oe-fix` settings and the boot-time wiring of the order-entry dialect registry
/// (F-040 Rules OEP-2, DEP-3): defaults, per-plugin enablement in both spellings, and the
/// configuration errors that stop the application.
@Tag("unit")
class OeFixConfigurationTest {

    /// The venue's class path only: no plugin directory.
    private static final PluginClassLoader CLASS_PATH =
            PluginClassLoader.open(null, OeFixConfigurationTest.class.getClassLoader());
    private static final String OTHER = "test.fix.4.4.oe";
    private static final String FIXT = "test.fix.5.0sp2.oe";

    private final OeFixConfiguration configuration = new OeFixConfiguration();

    // ---------------------------------------------------------------- properties

    @Test
    @DisplayName("properties default to the in tree fix 44 dialect")
    void propertiesDefaultToTheInTreeFix44Dialect() {
        OeFixProperties properties = bind(Map.of());

        assertThat(properties.enabled()).isTrue();
        assertThat(properties.defaultDialect()).isEqualTo("fix.4.4.oe.standard");
        assertThat(properties.dialects()).isEmpty();
        assertThat(properties.plugins()).isEmpty();
        assertThat(properties.isPluginEnabled("fix.4.4.oe.standard")).isTrue();
        assertThat(properties.pluginConfig("fix.4.4.oe.standard")).isEmpty();
    }

    @Test
    @DisplayName("properties bind dialects plugins and their configuration")
    void propertiesBindDialectsPluginsAndTheirConfiguration() {
        OeFixProperties properties = bind(Map.of(
                "market.oe-fix.default-dialect", "fix.4.4.acme",
                "market.oe-fix.dialects.ACMECLIENT", "fix.4.4.acme",
                "market.oe-fix.plugins.[fix.4.4.acme].config.tick", "0.01",
                "market.oe-fix.plugins.[fix.4.4.oe.standard].enabled", "false"));

        assertThat(properties.defaultDialect()).isEqualTo("fix.4.4.acme");
        assertThat(properties.dialects()).containsExactly(Map.entry("ACMECLIENT", "fix.4.4.acme"));
        assertThat(properties.pluginConfig("fix.4.4.acme")).containsExactly(Map.entry("tick", "0.01"));
        assertThat(properties.isPluginEnabled("fix.4.4.acme")).isTrue();
        assertThat(properties.isPluginEnabled("fix.4.4.oe.standard")).isFalse();
    }

    @Test
    @DisplayName("properties accept the market data spelling of plugin enablement")
    void propertiesAcceptTheMarketDataSpellingOfPluginEnablement() {
        OeFixProperties properties = bind(Map.of(
                "market.oe-fix.plugins.[fix.4.4.acme].config.enabled", "false"));

        assertThat(properties.isPluginEnabled("fix.4.4.acme")).isFalse();
    }

    @Test
    @DisplayName("properties explicit enabled wins over the config entry")
    void propertiesExplicitEnabledWinsOverTheConfigEntry() {
        OeFixProperties properties = bind(Map.of(
                "market.oe-fix.plugins.[fix.4.4.acme].enabled", "true",
                "market.oe-fix.plugins.[fix.4.4.acme].config.enabled", "false"));

        assertThat(properties.isPluginEnabled("fix.4.4.acme")).isTrue();
    }

    // ---------------------------------------------------------------- wiring

    @Test
    @DisplayName("registry with no settings loads the fix 44 dialect as the default")
    void registryWithNoSettingsLoadsTheFix44DialectAsTheDefault() {
        OeFixProperties properties = bind(Map.of());
        OeFixPluginRegistry registry = configuration.oeFixPluginRegistry(properties, CLASS_PATH);

        assertThat(registry.knownFormatIds()).contains("fix.4.4.oe.standard");
        OeFixFormatPlugin defaultPlugin = configuration.defaultOeFixPlugin(registry, properties);
        assertThat(defaultPlugin.manifest().formatId()).isEqualTo("fix.4.4.oe.standard");
        OeSessionDialects dialects = configuration.oeSessionDialects(registry, properties, features(false));
        OeOutboundSender sender = configuration.oeOutboundSender(dialects);
        assertThat(sender.dialects()).isSameAs(dialects);
        assertThat(dialects.defaultDialect().formatId()).isEqualTo("fix.4.4.oe.standard");
    }

    // ---------------------------------------------------------------- T-0181 dialects

    @Test
    @DisplayName("the session dialects negotiate as the feature set has it at start-up")
    void theSessionDialectsNegotiateAsTheFeatureSetHasItAtStartUp() {
        OeFixProperties properties = bind(Map.of("market.oe-fix.dialects.MAPPED", OTHER));
        OeFixPluginRegistry registry = started(new Fix44OeStandardPlugin(), new Renamed(OTHER, "FIX.4.4", null));

        OeSessionDialects on = configuration.oeSessionDialects(registry, properties, features(true));
        OeSessionDialects off = configuration.oeSessionDialects(registry, properties, features(false));

        assertThat(on.negotiation()).isTrue();
        assertThat(on.onLogon("MAPPED", "FIX.4.4", null, 1L)).isNull();
        on.onAcquired(1L, "MAPPED", 1L, "FIX.4.4");
        assertThat(on.forSession(1L).formatId()).isEqualTo(OTHER);
        assertThat(off.negotiation()).isFalse();
        off.onAcquired(1L, "MAPPED", 1L, "FIX.4.4");
        assertThat(off.forSession(1L).formatId()).isEqualTo("fix.4.4.oe.standard");
    }

    @Test
    @DisplayName("a default dialect with no session dictionary stops the start-up; a mapping to one is warned of")
    void aDefaultDialectWithNoSessionDictionaryStopsTheStartUp() {
        OeFixPluginRegistry registry = started(new Fix44OeStandardPlugin(), new Renamed(FIXT, "FIXT.1.1", "9"));

        assertThatThrownBy(() -> configuration.oeSessionDialects(registry,
                bind(Map.of("market.oe-fix.default-dialect", FIXT)), features(true)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("market.oe-fix.default-dialect")
                .hasMessageContaining("FIXT.1.1");
        OeSessionDialects mapped = configuration.oeSessionDialects(registry,
                bind(Map.of("market.oe-fix.dialects.FIXTCLIENT", FIXT)), features(true));
        assertThat(mapped.onLogon("FIXTCLIENT", "FIXT.1.1", null, 2L)).isNotNull();
        assertThat(OeFixConfiguration.SESSION_BEGIN_STRING).isEqualTo("FIX.4.4");
    }

    private static OeFixPluginRegistry started(final OeFixFormatPlugin... plugins) {
        OeFixPluginRegistry registry = new OeFixPluginRegistry(List.of(plugins), Map.of());
        registry.start();
        return registry;
    }

    private static FeatureSetHolder features(final boolean negotiation) {
        return new FeatureSetHolder(new MarketFeatureSet(EnumSet.noneOf(OrderTypeFeature.class),
                EnumSet.noneOf(TifFeature.class), EnumSet.noneOf(SideFeature.class),
                EnumSet.noneOf(PegTypeFeature.class), EnumSet.noneOf(ExecInstFeature.class),
                EnumSet.noneOf(MassOpFeature.class), EnumSet.noneOf(QuoteFeature.class),
                EnumSet.noneOf(CrossMultilegFeature.class), EnumSet.noneOf(PostTradeFeature.class),
                EnumSet.noneOf(MarketDataFeature.class), EnumSet.noneOf(PreTradeFeature.class),
                negotiation ? EnumSet.of(SessionLayerFeature.OE_DIALECT_NEGOTIATION)
                        : EnumSet.noneOf(SessionLayerFeature.class),
                EnumSet.noneOf(AuxChannelFeature.class)));
    }

    @Test
    @DisplayName("configuration is on unless the subsystem is disabled")
    void configurationIsOnUnlessTheSubsystemIsDisabled() {
        ConditionalOnProperty condition = OeFixConfiguration.class.getAnnotation(ConditionalOnProperty.class);

        assertThat(condition.name()).containsExactly("market.oe-fix.enabled");
        assertThat(condition.havingValue()).isEqualTo("true");
        assertThat(condition.matchIfMissing()).isTrue();
    }

    @Test
    @DisplayName("boot fails when the default dialect is not loaded")
    void bootFailsWhenTheDefaultDialectIsNotLoaded() {
        OeFixProperties properties = bind(Map.of("market.oe-fix.default-dialect", "fix.9.9.missing"));

        assertThatThrownBy(() -> configuration.oeFixPluginRegistry(properties, CLASS_PATH))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("market.oe-fix.default-dialect")
                .hasMessageContaining("fix.9.9.missing");
    }

    @Test
    @DisplayName("boot fails when the default dialect plugin is disabled")
    void bootFailsWhenTheDefaultDialectPluginIsDisabled() {
        OeFixProperties properties = bind(Map.of(
                "market.oe-fix.plugins.[fix.4.4.oe.standard].enabled", "false"));

        assertThatThrownBy(() -> configuration.oeFixPluginRegistry(properties, CLASS_PATH))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("fix.4.4.oe.standard")
                .hasMessageContaining("names no loaded");
    }

    @Test
    @DisplayName("boot fails when a session is bound to an unknown dialect")
    void bootFailsWhenASessionIsBoundToAnUnknownDialect() {
        OeFixProperties properties = bind(Map.of("market.oe-fix.dialects.ACMECLIENT", "fix.4.4.acme"));

        assertThatThrownBy(() -> configuration.oeFixPluginRegistry(properties, CLASS_PATH))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("market.oe-fix.dialects.ACMECLIENT")
                .hasMessageContaining("fix.4.4.acme");
    }

    @Test
    @DisplayName("boot accepts a session bound to a loaded dialect")
    void bootAcceptsASessionBoundToALoadedDialect() {
        OeFixProperties properties = bind(Map.of("market.oe-fix.dialects.ACMECLIENT", "fix.4.4.oe.standard"));

        assertThat(configuration.oeFixPluginRegistry(properties, CLASS_PATH).knownFormatIds())
                .contains("fix.4.4.oe.standard");
    }

    @Test
    @DisplayName("registry refuses a directory plugin that declares an incompatible plugin api version")
    void registryRefusesADirectoryPluginThatDeclaresAnIncompatiblePluginApiVersion(@TempDir final Path dir)
            throws IOException {
        Files.write(dir.resolve("next-major.jar"), serviceJar(TestOePlugins.NextMajor.class.getName()));
        try (PluginClassLoader plugins = PluginClassLoader.open(dir, getClass().getClassLoader())) {
            assertThatThrownBy(() -> configuration.oeFixPluginRegistry(bind(Map.of()), plugins))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("'test.next.major'")
                    .hasMessageContaining("declares plugin API version 2.0.0")
                    .hasMessageContaining("start-up refused");
        }
    }

    /// A jar holding only a service file that names a test plugin on the class path (T-0413).
    private static byte[] serviceJar(final String provider) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (JarOutputStream out = new JarOutputStream(bytes)) {
            out.putNextEntry(new JarEntry("META-INF/services/" + OeFixFormatPlugin.class.getName()));
            out.write((provider + "\n").getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        return bytes.toByteArray();
    }

    private static OeFixProperties bind(final Map<String, String> source) {
        return new Binder(new MapConfigurationPropertySource(source))
                .bindOrCreate("market.oe-fix", OeFixProperties.class);
    }

    /// The standard FIX 4.4 dialect under another format id and `BeginString`.
    private static final class Renamed implements OeFixFormatPlugin {
        private final OeFixFormatPlugin base = new Fix44OeStandardPlugin();
        private final OePluginManifest manifest;

        Renamed(final String formatId, final String beginString, final @Nullable String applVerId) {
            this.manifest = new OePluginManifest(formatId, 1, beginString, Optional.empty(),
                    Optional.ofNullable(applVerId), 0);
        }

        @Override
        public OePluginManifest manifest() {
            return manifest;
        }

        @Override
        public InputStream dictionarySource() throws IOException {
            return base.dictionarySource();
        }

        @Override
        public OeCapabilities capabilities() {
            return base.capabilities();
        }

        @Override
        public void start(final OeStartupContext ctx) throws Exception {
            base.start(ctx);
        }

        @Override
        public void stop() throws Exception {
            base.stop();
        }

        @Override
        public boolean decodeApplicationMessage(final long msgType, final byte[] buf, final int offset,
                final int length, final OeRequestSink sink) {
            return base.decodeApplicationMessage(msgType, buf, offset, length, sink);
        }

        @Override
        public int encodeExecutionReportBody(final OeExecReportView view, final byte[] out, final int offset) {
            return base.encodeExecutionReportBody(view, out, offset);
        }

        @Override
        public int encodeOrderCancelRejectBody(final OeCancelRejectView view, final byte[] out, final int offset) {
            return base.encodeOrderCancelRejectBody(view, out, offset);
        }

        @Override
        public int encodeBusinessRejectBody(final OeRejectView view, final byte[] out, final int offset) {
            return base.encodeBusinessRejectBody(view, out, offset);
        }
    }
}
