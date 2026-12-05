/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import com.soliscode.market.api.Session;
import com.soliscode.market.api.fixmd.spi.MdFixFormatPlugin;
import com.soliscode.market.api.fixmd.spi.MdRejectReason;
import com.soliscode.market.api.fixmd.spi.MdRequestView;
import com.soliscode.market.api.fixmd.spi.PluginManifest;
import com.soliscode.market.api.fixmd.spi.StartupContext;
import com.soliscode.market.api.fixmd.spi.events.IncrementalRefreshEvent;
import com.soliscode.market.api.fixmd.spi.events.SecurityStatusEvent;
import com.soliscode.market.api.fixmd.spi.events.SnapshotEvent;
import com.soliscode.market.api.fixmd.spi.events.TradePrintEvent;
import com.soliscode.market.api.fixmd.spi.events.TradingSessionStatusEvent;
import com.soliscode.market.api.plugin.PluginApiVersion;
import com.soliscode.market.app.plugin.PluginClassLoader;
import com.soliscode.market.marketdata.fixmd.admin.AdminEventQueue;
import com.soliscode.market.marketdata.fixmd.admin.AdminEventWriterThread;
import com.soliscode.market.marketdata.fixmd.metrics.MdFixMetrics;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0413, T-0585 (ADR 051 §2): the FIX market-data registry discovers its plugins through the plugin
/// class loader and refuses start-up for one that declares any version but the venue's.
@Tag("unit")
class MdFixPluginDiscoveryTest {

    @Test
    @DisplayName("the registry refuses a directory plugin that declares a newer version and says to rebuild it")
    void theRegistryRefusesADirectoryPluginThatDeclaresANewerVersion(@TempDir final Path dir) throws IOException {
        assertRefused(dir, NewerMdPlugin.class, "Start-up refused. Plugin 'test.md.newer' ("
                + NewerMdPlugin.class.getName() + ", " + jar(NewerMdPlugin.class) + ") does not work with plugin API "
                + PluginApiVersion.CURRENT + ": it declares plugin API version 0.1.99. Rebuild it for API "
                + PluginApiVersion.CURRENT + ".");
    }

    @Test
    @DisplayName("a market data plugin built for an older API is told to be rebuilt, in exactly these words")
    void aMarketDataPluginBuiltForAnOlderApiIsToldToBeRebuilt(@TempDir final Path dir) throws IOException {
        assertRefused(dir, OldMdPlugin.class, "Start-up refused. Plugin 'test.md.old' ("
                + OldMdPlugin.class.getName() + ", " + jar(OldMdPlugin.class) + ") does not work with plugin API "
                + PluginApiVersion.CURRENT + ": it declares plugin API version 8.0.0. Rebuild it for API "
                + PluginApiVersion.CURRENT + ".");
    }

    private static String jar(final Class<?> plugin) {
        return plugin.getProtectionDomain().getCodeSource().getLocation().toString();
    }

    private static void assertRefused(final Path dir, final Class<? extends MdFixFormatPlugin> plugin,
            final String message) throws IOException {
        try (OutputStream file = Files.newOutputStream(dir.resolve("md.jar"));
                JarOutputStream out = new JarOutputStream(file)) {
            out.putNextEntry(new JarEntry("META-INF/services/" + MdFixFormatPlugin.class.getName()));
            out.write((plugin.getName() + "\n").getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        MdFixConfiguration configuration = new MdFixConfiguration();
        MdFixProperties properties = new Binder(new MapConfigurationPropertySource(Map.of()))
                .bindOrCreate("market.md-fix", MdFixProperties.class);
        AdminEventQueue queue = new AdminEventQueue(16);
        try (PluginClassLoader plugins = PluginClassLoader.open(dir,
                MdFixPluginDiscoveryTest.class.getClassLoader())) {
            assertThatThrownBy(() -> configuration.mdFixPluginRegistry(configuration.dictionaryMerger(),
                    new MdFixMetrics(new SimpleMeterRegistry()), queue,
                    new AdminEventWriterThread(queue, event -> { }), properties, plugins))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage(message);
        }
    }

    /// A market-data plugin declaring plugin API 0.1.99, newer than the venue's.
    public static final class NewerMdPlugin extends BaseMdPlugin {

        /// Creates the plugin.
        public NewerMdPlugin() {
            super("test.md.newer", "0.1.99");
        }
    }

    /// A market-data plugin declaring plugin API 8.0.0, the version before 0.1.0.
    public static final class OldMdPlugin extends BaseMdPlugin {

        /// Creates the plugin.
        public OldMdPlugin() {
            super("test.md.old", "8.0.0");
        }
    }

    /// Discovery reads only a plugin's manifest and version.
    abstract static class BaseMdPlugin implements MdFixFormatPlugin {

        private final String formatId;
        private final String version;

        BaseMdPlugin(final String formatIdArg, final String versionArg) {
            this.formatId = formatIdArg;
            this.version = versionArg;
        }

        @Override
        public PluginManifest manifest() {
            return new PluginManifest(formatId, 1, "FIX.4.4", Optional.empty(), Optional.empty(), 0);
        }

        @Override
        public String pluginApiVersion() {
            return version;
        }

        @Override
        public InputStream dictionarySource() {
            throw new UnsupportedOperationException();
        }

        @Override
        public void start(final StartupContext ctx) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void stop() {
        }

        @Override
        public int encodeIncrementalRefreshBody(final IncrementalRefreshEvent event, final byte[] buf,
                final int offset) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int encodeSnapshotFullRefreshBody(final SnapshotEvent event, final byte[] buf, final int offset) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int encodeTradePrintBody(final TradePrintEvent event, final byte[] buf, final int offset) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int encodeSecurityStatusBody(final SecurityStatusEvent event, final byte[] buf, final int offset) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int encodeTradingSessionStatusBody(final TradingSessionStatusEvent event, final byte[] buf,
                final int offset) {
            throw new UnsupportedOperationException();
        }

        @Override
        public @Nullable Object parseDialectMdReqExtensions(final Session session, final MdRequestView request) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int encodeMdRequestReject(final Session session, final MdRejectReason reason,
                final CharSequence text, final byte[] buf, final int offset) {
            throw new UnsupportedOperationException();
        }
    }
}
