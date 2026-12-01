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
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.support.BeanDefinitionBuilder;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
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
import com.soliscode.market.api.fixoe.spi.OeMassCancelReportView;
import com.soliscode.market.api.fixoe.spi.OePluginManifest;
import com.soliscode.market.api.fixoe.spi.OeRejectView;
import com.soliscode.market.api.fixoe.spi.OeRequestSink;
import com.soliscode.market.api.fixoe.spi.OeStartupContext;
import com.soliscode.market.api.fixoe.spi.OeThrottleExtension;
import com.soliscode.market.app.plugin.PluginClassLoader;
import com.soliscode.market.app.plugin.TestOePlugins;
import com.soliscode.market.session.OeOutboundSender;
import com.soliscode.market.session.fixoe.OeFixPluginRegistry;
import com.soliscode.market.session.fixoe.OeSessionDialects;
import com.soliscode.market.session.fixoe.OeSessionSetup;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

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

    private static final OeSessionSetup BY_VERSION =
            OeSessionSetup.byVersion(OeFixConfiguration.SESSION_BEGIN_STRING);
    private static final OeSessionSetup REPLICATED =
            OeSessionSetup.oneVersion(OeFixConfiguration.SESSION_BEGIN_STRING);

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
        OeSessionDialects dialects = configuration.oeSessionDialects(registry, properties, features(false), BY_VERSION);
        OeOutboundSender sender = configuration.oeOutboundSender(dialects, 16_384);
        assertThat(sender.dialects()).isSameAs(dialects);
        assertThat(dialects.defaultDialect().formatId()).isEqualTo("fix.4.4.oe.standard");
    }

    // ---------------------------------------------------------------- T-0181 dialects

    @Test
    @DisplayName("the session dialects negotiate as the feature set has it at start-up")
    void theSessionDialectsNegotiateAsTheFeatureSetHasItAtStartUp() {
        OeFixProperties properties = bind(Map.of("market.oe-fix.dialects.MAPPED", OTHER));
        OeFixPluginRegistry registry = started(new Fix44OeStandardPlugin(), new Renamed(OTHER, "FIX.4.4", null));

        OeSessionDialects on = configuration.oeSessionDialects(registry, properties, features(true), BY_VERSION);
        OeSessionDialects off = configuration.oeSessionDialects(registry, properties, features(false), BY_VERSION);

        assertThat(on.negotiation()).isTrue();
        assertThat(on.onLogon("MAPPED", "FIX.4.4", null, 1L)).isNull();
        on.onAcquired(1L, "MAPPED", 1L, "FIX.4.4");
        assertThat(on.forSession(1L).formatId()).isEqualTo(OTHER);
        assertThat(off.negotiation()).isFalse();
        off.onAcquired(1L, "MAPPED", 1L, "FIX.4.4");
        assertThat(off.forSession(1L).formatId()).isEqualTo("fix.4.4.oe.standard");
    }

    @Test
    @DisplayName("T-0182: with replication a FIXT.1.1 default stops the start-up, and its mapping's Logons are refused")
    void withReplicationFixtIsNotSupported() {
        OeFixPluginRegistry registry = started(new Fix44OeStandardPlugin(), new Renamed(FIXT, "FIXT.1.1", "9"));

        assertThatThrownBy(() -> configuration.oeSessionDialects(registry,
                bind(Map.of("market.oe-fix.default-dialect", FIXT)), features(true), REPLICATED))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("market.oe-fix.default-dialect: The default order-entry dialect '" + FIXT
                        + "' has BeginString FIXT.1.1, for which the order-entry engine has no session dictionary "
                        + "(it has [FIX.4.4]); it is not supported yet");
        OeSessionDialects mapped = configuration.oeSessionDialects(registry,
                bind(Map.of("market.oe-fix.dialects.FIXTCLIENT", FIXT)), features(true), REPLICATED);
        assertThat(mapped.onLogon("FIXTCLIENT", "FIXT.1.1", null, 2L)).isEqualTo(new OeSessionDialects.LogonRefusal(
                "UNSUPPORTED_DIALECT: FIXT.1.1 order entry (" + FIXT + ") is not supported"));
        assertThat(OeFixConfiguration.SESSION_BEGIN_STRING).isEqualTo("FIX.4.4");
    }

    @Test
    @DisplayName("T-0182: without replication a FIXT.1.1 dialect needs ApplVerID 9, and FIX 4.2 has no dictionary")
    void withoutReplicationOnlyApplVerId9IsSupported() {
        OeFixPluginRegistry registry = started(new Fix44OeStandardPlugin(), new Renamed(FIXT, "FIXT.1.1", "9"),
                new Renamed("test.sp1", "FIXT.1.1", "8"), new Renamed("test.42", "FIX.4.2", null));

        assertThat(configuration.oeSessionDialects(registry, bind(Map.of("market.oe-fix.default-dialect", FIXT)),
                features(true), BY_VERSION).defaultDialect().formatId()).isEqualTo(FIXT);
        assertThatThrownBy(() -> configuration.oeSessionDialects(registry,
                bind(Map.of("market.oe-fix.default-dialect", "test.sp1")), features(true), BY_VERSION))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("market.oe-fix.default-dialect: The default order-entry dialect 'test.sp1' has "
                        + "ApplVerID 8, but FIXT.1.1 order entry supports only ApplVerID 9");
        assertThatThrownBy(() -> configuration.oeSessionDialects(registry,
                bind(Map.of("market.oe-fix.default-dialect", "test.42")), features(true), BY_VERSION))
                .hasMessageEndingWith("(it has [FIX.4.4, FIXT.1.1]); it is not supported yet");
    }

    @Test
    @DisplayName("T-0182: a mapping that cannot be bound is warned of, with why")
    void aMappingThatCannotBeBoundIsWarnedOf() {
        OeFixPluginRegistry registry = started(new Fix44OeStandardPlugin(), new Renamed(FIXT, "FIXT.1.1", "9"),
                new Renamed("test.sp1", "FIXT.1.1", "8"));
        OeFixProperties properties = bind(Map.of("market.oe-fix.dialects.SP1", "test.sp1",
                "market.oe-fix.dialects.SP2", FIXT));

        assertThat(warnings(() -> configuration.oeSessionDialects(registry, properties, features(true), BY_VERSION)))
                .containsExactly("market.oe-fix.dialects.SP1 = test.sp1 has ApplVerID 8, but FIXT.1.1 order entry "
                        + "supports only ApplVerID 9: its Logons are refused");
        assertThat(warnings(() -> configuration.oeSessionDialects(registry, properties, features(true), REPLICATED)))
                .containsExactlyInAnyOrder("market.oe-fix.dialects.SP1 = test.sp1 has BeginString FIXT.1.1, which "
                        + "order entry does not support yet: its Logons are refused",
                        "market.oe-fix.dialects.SP2 = " + FIXT + " has BeginString FIXT.1.1, which order entry does "
                        + "not support yet: its Logons are refused");
    }

    @Test
    @DisplayName("T-0182: the setup is replication's where its archive is defined, which is not created to find out")
    void theSetupIsReplicationsWhereItsArchiveIsDefined() {
        DefaultListableBeanFactory beans = new DefaultListableBeanFactory();
        assertThat(configuration.oeSessionSetup(beans).versions()).containsExactly("FIX.4.4", "FIXT.1.1");

        beans.registerBeanDefinition("archive", BeanDefinitionBuilder.genericBeanDefinition(
                SessionReplicationArchive.class, () -> {
                    throw new IllegalStateException("created");
                }).getBeanDefinition());
        assertThat(configuration.oeSessionSetup(beans).versions()).containsExactly("FIX.4.4");
        assertThat(beans.containsSingleton("archive")).isFalse();
    }

    @Test
    @DisplayName("T-0182: drop copy has its FIX 4.4 dialect even when the settings turn that plugin off")
    void dropCopyHasItsDialectWhenItsPluginIsOff() {
        OeFixProperties properties = bind(Map.of("market.oe-fix.plugins.[fix.4.4.oe.standard].enabled", "false",
                "market.oe-fix.default-dialect", FIXT));
        OeFixPluginRegistry registry = started(new Renamed(FIXT, "FIXT.1.1", "9"));
        OeSessionDialects dialects = configuration.oeSessionDialects(registry, properties, features(true), BY_VERSION);

        assertThat(properties.isPluginEnabled("fix.4.4.oe.standard")).isFalse();
        assertThat(dialects.defaultDialect().formatId()).isEqualTo(FIXT);
        assertThat(dialects.byFormatId("fix.4.4.oe.standard")).isNull();
        assertThat(dialects.dropCopyDialect().formatId()).isEqualTo("fix.4.4.oe.standard");
        assertThat(dialects.dropCopyDialect().plugin()).isSameAs(registry.dropCopyPlugin());
    }

    @Test
    @DisplayName("T-0182: the venue finds its SP2 dialect, uses it as the default or a mapping, and takes its Logons")
    void theVenueFindsItsSp2Dialect() {
        String sp2 = "fix.5.0sp2.oe.standard";
        OeFixProperties asDefault = bind(Map.of("market.oe-fix.default-dialect", sp2));
        OeFixProperties mapped = bind(Map.of("market.oe-fix.dialects.SP2", sp2));
        for (final OeFixProperties properties : List.of(asDefault, mapped)) {
            OeFixPluginRegistry registry = configuration.oeFixPluginRegistry(properties, CLASS_PATH);
            assertThat(registry.knownFormatIds()).contains("fix.4.4.oe.standard", sp2);
            OeSessionDialects dialects =
                    configuration.oeSessionDialects(registry, properties, features(true), BY_VERSION);
            assertThat(dialects.onLogon("SP2", "FIXT.1.1", "9", 1L)).isNull();
            assertThat(dialects.onLogon("SP2", "FIXT.1.1", "8", 2L)).isEqualTo(
                    new OeSessionDialects.LogonRefusal("APPLVERID_MISMATCH: expected=9 received=8"));
            assertThat(dialects.onLogon("SP2", "FIX.4.4", null, 3L)).isEqualTo(new OeSessionDialects.LogonRefusal(
                    "BEGINSTRING_MISMATCH: expected=FIXT.1.1 received=FIX.4.4"));
            registry.stop();
        }

        OeFixPluginRegistry registry = configuration.oeFixPluginRegistry(mapped, CLASS_PATH);
        assertThat(configuration.oeSessionDialects(registry, mapped, features(true), REPLICATED)
                .onLogon("SP2", "FIXT.1.1", "9", 4L)).isEqualTo(new OeSessionDialects.LogonRefusal(
                        "UNSUPPORTED_DIALECT: FIXT.1.1 order entry (" + sp2 + ") is not supported"));
        registry.stop();
        OeFixPluginRegistry off = configuration.oeFixPluginRegistry(
                bind(Map.of("market.oe-fix.plugins.[" + sp2 + "].enabled", "false")), CLASS_PATH);
        assertThat(off.knownFormatIds()).contains("fix.4.4.oe.standard").doesNotContain(sp2);
        off.stop();
    }

    private static List<String> warnings(final Runnable run) {
        Logger logger = (Logger) LoggerFactory.getLogger(OeFixConfiguration.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            run.run();
        } finally {
            logger.detachAppender(appender);
        }
        return appender.list.stream().filter(e -> e.getLevel() == Level.WARN)
                .map(ILoggingEvent::getFormattedMessage).toList();
    }

    private static OeFixPluginRegistry started(final OeFixFormatPlugin... plugins) {
        OeFixPluginRegistry registry = new OeFixPluginRegistry(List.of(plugins), Map.of(),
                new Fix44OeStandardPlugin());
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
                    .hasMessageContaining("declares plugin API version 3.0.0")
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

        @Override
        public int encodeMassCancelReportBody(final OeMassCancelReportView view, final byte[] out,
                final int offset) {
            return base.encodeMassCancelReportBody(view, out, offset);
        }

        @Override
        public @Nullable OeThrottleExtension throttleExtension() {
            return base.throttleExtension();
        }

        @Override
        public String pluginApiVersion() {
            return base.pluginApiVersion();
        }
    }
}
