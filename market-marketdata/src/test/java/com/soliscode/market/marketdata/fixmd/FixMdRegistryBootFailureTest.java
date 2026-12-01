/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;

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
import com.soliscode.market.marketdata.fixmd.admin.AdminEventQueue;
import com.soliscode.market.marketdata.fixmd.admin.AdminEventWriterThread;
import com.soliscode.market.marketdata.fixmd.metrics.MdFixMetrics;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Boot-failure integration tests for the F-038 plugin registry.
///
/// **Covered acceptance criteria:**
///   - **AC-2 (FMP-3)** — duplicate `(formatId, schemaVersion)` rejected at boot.
///   - **AC-17 (DIC-2)** — malformed dictionary XML rejected at boot, error
///     names the offending plugin.
///   - **EXT-2** — overlay plugin whose `extendsBase` is not loaded rejected
///     at boot.
final class FixMdRegistryBootFailureTest {

    private static final MdFixPluginRegistry.RegistryConfig CONFIG =
            new MdFixPluginRegistry.RegistryConfig(3, 1_000_000_000L, 4, Map.of());

    @Test
    void duplicateFormatIdRejectedAtBoot() {
        final StubPlugin a = new StubPlugin("fix.4.4.standard", 1, "FIX.4.4", null, fix44Bytes());
        final StubPlugin b = new StubPlugin("fix.4.4.standard", 1, "FIX.4.4", null, fix44Bytes());

        final MdFixPluginRegistry registry = newRegistry(List.of(a, b));

        assertThatThrownBy(registry::start)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Duplicate plugin identity")
                .hasMessageContaining("fix.4.4.standard");
    }

    @Test
    void malformedDictionaryRejectedAtBootNamingPlugin() {
        final byte[] malformed = "<fix major=\"4\" minor=\"4\"><not-closed".getBytes(StandardCharsets.UTF_8);
        final StubPlugin a = new StubPlugin("fix.4.4.broken", 1, "FIX.4.4", null, malformed);
        final MdFixPluginRegistry registry = newRegistry(List.of(a));

        assertThatThrownBy(registry::start)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("fix.4.4.broken");
    }

    @Test
    void overlayMissingBaseRejectedAtBoot() {
        final StubPlugin overlay = new StubPlugin(
                "fix.4.4.cme.overlay", 1, "FIX.4.4", "fix.4.4.standard", fix44Bytes());
        final MdFixPluginRegistry registry = newRegistry(List.of(overlay));

        assertThatThrownBy(registry::start)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("fix.4.4.cme.overlay")
                .hasMessageContaining("fix.4.4.standard");
    }

    @Test
    void differentSchemaVersionsAreAllowed() {
        final StubPlugin v1 = new StubPlugin("fix.4.4.standard", 1, "FIX.4.4", null, fix44Bytes());
        final StubPlugin v2 = new StubPlugin("fix.4.4.standard", 2, "FIX.4.4", null, fix44Bytes());
        final MdFixPluginRegistry registry = newRegistry(List.of(v1, v2));

        // Both plugins share formatId but have different schemaVersion — FMP-3
        // is on the (formatId, schemaVersion) tuple, so this combination is
        // accepted at boot. (Whether a venue should *route* through both is a
        // separate dialect-resolution concern.)
        registry.start();
    }

    private static byte[] fix44Bytes() {
        try (InputStream in = FixMdRegistryBootFailureTest.class.getClassLoader()
                .getResourceAsStream("FIX44.xml")) {
            if (in == null) {
                throw new IllegalStateException("FIX44.xml not on classpath");
            }
            return in.readAllBytes();
        } catch (final java.io.IOException ex) {
            throw new IllegalStateException("Failed to read FIX44.xml", ex);
        }
    }

    private static MdFixPluginRegistry newRegistry(final List<MdFixFormatPlugin> plugins) {
        final DictionaryMerger merger = new DictionaryMerger();
        final MdFixMetrics metrics = new MdFixMetrics(new SimpleMeterRegistry());
        final AdminEventQueue queue = new AdminEventQueue(16);
        final AdminEventWriterThread writer = new AdminEventWriterThread(queue, event -> { });
        return new MdFixPluginRegistry(plugins, merger, metrics, queue, writer, CONFIG);
    }

    /// Minimal `MdFixFormatPlugin` for boot-failure exercises. All encode methods
    /// return zero (the tests never invoke them); `dictionarySource` returns
    /// the bytes the test supplied so DIC-2 malformed-XML paths can be driven.
    private static final class StubPlugin implements MdFixFormatPlugin {

        private final PluginManifest manifest;
        private final byte[] dictBytes;

        StubPlugin(final String formatId, final int schemaVersion, final String beginString,
                   final String extendsBase, final byte[] dictBytesArg) {
            this.manifest = new PluginManifest(
                    formatId, schemaVersion, beginString,
                    extendsBase == null ? Optional.empty() : Optional.of(extendsBase),
                    Optional.empty(), 0);
            this.dictBytes = dictBytesArg;
        }

        @Override
        public String pluginApiVersion() {
            return PluginApiVersion.CURRENT;
        }

        @Override
        public PluginManifest manifest() {
            return manifest;
        }

        @Override
        public InputStream dictionarySource() {
            return new ByteArrayInputStream(dictBytes);
        }

        @Override public void start(final StartupContext ctx) { }
        @Override public void stop() { }

        @Override
        public int encodeIncrementalRefreshBody(
                final IncrementalRefreshEvent e, final byte[] b, final int o) {
            return 0;
        }

        @Override
        public int encodeSnapshotFullRefreshBody(
                final SnapshotEvent e, final byte[] b, final int o) {
            return 0;
        }

        @Override
        public int encodeTradePrintBody(
                final TradePrintEvent e, final byte[] b, final int o) {
            return 0;
        }

        @Override
        public int encodeSecurityStatusBody(
                final SecurityStatusEvent e, final byte[] b, final int o) {
            return 0;
        }

        @Override
        public int encodeTradingSessionStatusBody(
                final TradingSessionStatusEvent e, final byte[] b, final int o) {
            return 0;
        }

        @Override
        public Object parseDialectMdReqExtensions(final Session s, final MdRequestView r) {
            return null;
        }

        @Override
        public int encodeMdRequestReject(
                final Session s, final MdRejectReason r,
                final CharSequence id, final byte[] b, final int o) {
            return 0;
        }
    }
}
