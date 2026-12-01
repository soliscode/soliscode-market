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

import org.junit.jupiter.api.Tag;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Success-path and accessor-edge unit tests for {@link MdFixPluginRegistry}.
/// Complements `FixMdRegistryBootFailureTest` (boot rejections) by exercising
/// the lookups, dense-index map, non-`<fix>` root rejection, double-start
/// guard, and stop() best-effort swallow.
@Tag("unit")
final class MdFixPluginRegistryAccessorTest {

    private static final MdFixPluginRegistry.RegistryConfig CONFIG =
            new MdFixPluginRegistry.RegistryConfig(3, 1_000_000_000L, 4, Map.of());

    @Test
    void accessorsResolveLoadedPluginAndDictionary() {
        final StubPlugin a = new StubPlugin("fix.4.4.standard", 1, "FIX.4.4", null, fix44Bytes());
        final MdFixPluginRegistry registry = newRegistry(List.of(a));
        registry.start();

        assertThat(registry.pluginByFormatId("fix.4.4.standard")).isNotNull();
        assertThat(registry.effectiveDictionary("fix.4.4.standard")).isNotNull();
        assertThat(registry.pluginIndex("fix.4.4.standard")).isZero();
        assertThat(registry.pluginAtIndex(0)).isNotNull();
        assertThat(registry.knownFormatIds()).containsExactly("fix.4.4.standard");
        assertThat(registry.loadedManifests()).hasSize(1);
        assertThat(registry.loadDurationNanos("fix.4.4.standard")).isGreaterThanOrEqualTo(0L);
    }

    @Test
    void unknownFormatIdLookupsThrowIllegalArgument() {
        final StubPlugin a = new StubPlugin("fix.4.4.standard", 1, "FIX.4.4", null, fix44Bytes());
        final MdFixPluginRegistry registry = newRegistry(List.of(a));
        registry.start();

        assertThatThrownBy(() -> registry.pluginByFormatId("missing"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> registry.effectiveDictionary("missing"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> registry.pluginIndex("missing"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void pluginAtIndexOutOfRangeThrows() {
        final StubPlugin a = new StubPlugin("fix.4.4.standard", 1, "FIX.4.4", null, fix44Bytes());
        final MdFixPluginRegistry registry = newRegistry(List.of(a));
        registry.start();

        assertThatThrownBy(() -> registry.pluginAtIndex(5))
                .isInstanceOf(IndexOutOfBoundsException.class);
        assertThatThrownBy(() -> registry.pluginAtIndex(-1))
                .isInstanceOf(IndexOutOfBoundsException.class);
    }

    @Test
    void doubleStartRejected() {
        final StubPlugin a = new StubPlugin("fix.4.4.standard", 1, "FIX.4.4", null, fix44Bytes());
        final MdFixPluginRegistry registry = newRegistry(List.of(a));
        registry.start();
        assertThatThrownBy(registry::start)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("already started");
    }

    @Test
    void nonFixRootRejectedAtBoot() {
        // Well-formed XML, but the root element is not <fix> → DIC-2 reject.
        final byte[] wrongRoot =
                "<dictionary><fields/></dictionary>".getBytes(StandardCharsets.UTF_8);
        final StubPlugin a = new StubPlugin("fix.4.4.wrongroot", 1, "FIX.4.4", null, wrongRoot);
        final MdFixPluginRegistry registry = newRegistry(List.of(a));
        assertThatThrownBy(registry::start)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("DIC-2");
    }

    @Test
    void stopSwallowsPluginThatThrows() {
        final StubPlugin good = new StubPlugin("fix.4.4.standard", 1, "FIX.4.4", null, fix44Bytes());
        good.throwOnStop = true;
        final MdFixPluginRegistry registry = newRegistry(List.of(good));
        registry.start();
        // SafePluginProxy.stop() catches the delegate's stop() exception, and
        // the registry's stop() additionally guards — no throw escapes.
        registry.stop();
    }

    private static byte[] fix44Bytes() {
        try (InputStream in = MdFixPluginRegistryAccessorTest.class.getClassLoader()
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

    private static final class StubPlugin implements MdFixFormatPlugin {

        private final PluginManifest manifest;
        private final byte[] dictBytes;
        private boolean throwOnStop;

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

        @Override
        public void stop() {
            if (throwOnStop) {
                throw new RuntimeException("stop boom");
            }
        }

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
