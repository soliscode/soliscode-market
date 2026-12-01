/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixoe;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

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
import com.soliscode.market.api.fixoe.spi.OeUserNotificationView;
import com.soliscode.market.api.fixoe.spi.OeUserRequestSink;
import com.soliscode.market.api.fixoe.spi.OeUserResponseView;
import com.soliscode.market.api.plugin.PluginApiVersion;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// The order-entry dialect registry's boot contract (F-040 Rules OEP-3, DEP-3, DEP-4): what it
/// loads, how plugins are looked up, and every way an invalid plugin stops the boot.
@Tag("unit")
class OeFixPluginRegistryTest {

    private static final String VALID_DICTIONARY = "<fix major=\"4\" minor=\"4\"><messages/></fix>";

    private final List<String> lifecycle = new ArrayList<>();

    @Test
    @DisplayName("loads the in tree plugin and assigns dense indexes")
    void loadsTheInTreePluginAndAssignsDenseIndexes() {
        StubPlugin acme = new StubPlugin("fix.4.4.acme", 1, "FIX.4.4", Optional.empty());
        OeFixPluginRegistry registry = new OeFixPluginRegistry(
                List.of(new Fix44OeStandardPlugin(), acme), Map.of(),
                new Fix44OeStandardPlugin());
        registry.start();

        assertThat(registry.knownFormatIds()).containsExactlyInAnyOrder("fix.4.4.oe.standard", "fix.4.4.acme");
        assertThat(registry.pluginIndex("fix.4.4.oe.standard")).isZero();
        assertThat(registry.pluginIndex("fix.4.4.acme")).isEqualTo(1);
        assertThat(registry.pluginAtIndex(1).manifest().formatId()).isEqualTo("fix.4.4.acme");
        assertThat(registry.pluginByFormatId("fix.4.4.oe.standard").manifest().beginString()).isEqualTo("FIX.4.4");
        assertThat(registry.loadedManifests()).hasSize(2);
    }

    @Test
    void wrapsEachPluginInTheDegradationProxy() {
        StubPlugin throwing = new StubPlugin("fix.4.4.acme", 1, "FIX.4.4", Optional.empty());
        throwing.failEncode = true;
        OeFixPluginRegistry registry = new OeFixPluginRegistry(List.of(throwing), Map.of(),
                new Fix44OeStandardPlugin());
        registry.start();

        OeFixFormatPlugin loaded = registry.pluginByFormatId("fix.4.4.acme");
        assertThat(loaded).isInstanceOf(SafeOePluginProxy.class);
        // A plugin that throws on the message path degrades to "could not encode", not a crash.
        assertThat(loaded.encodeExecutionReportBody(new MutableOeExecReportView(), new byte[16], 0)).isEqualTo(-1);
        assertThat(((SafeOePluginProxy) loaded).errorCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("a throttle extension that is not what the plugin says refuses start up before any plugin starts")
    void aThrottleExtensionThatIsNotWhatThePluginSaysRefusesStartUp() {
        for (final boolean declared : new boolean[] {true, false}) {
            StubPlugin first = new StubPlugin("fix.4.4.first", 1, "FIX.4.4", Optional.empty());
            StubPlugin wrong = new StubPlugin("fix.4.4.wrong", 1, "FIX.4.4", Optional.empty());
            wrong.declaresExtension = declared;
            wrong.extension = declared ? null : mock(OeThrottleExtension.class);
            OeFixPluginRegistry registry = new OeFixPluginRegistry(List.of(first, wrong), Map.of(),
                new Fix44OeStandardPlugin());

            assertThatThrownBy(registry::start).isInstanceOf(IllegalStateException.class)
                    .hasMessage("Start-up refused. Plugin fix.4.4.wrong says its throttle extension is "
                            + (declared ? "on, but it does not provide one." : "off, but it provides one."));
            assertThat(lifecycle).as("nothing was started").isEmpty();
        }
    }

    @Test
    @DisplayName("a throttle extension that throws is isolated as its plugin is, and its results pass through")
    void aThrottleExtensionThatThrowsIsIsolatedAsItsPluginIs() {
        OeThrottleExtension extension = mock(OeThrottleExtension.class);
        StubPlugin plugin = new StubPlugin("fix.4.4.acme", 1, "FIX.4.4", Optional.empty());
        plugin.declaresExtension = true;
        plugin.extension = extension;
        OeFixPluginRegistry registry = new OeFixPluginRegistry(List.of(plugin), Map.of(),
                new Fix44OeStandardPlugin());
        registry.start();
        SafeOePluginProxy proxy = (SafeOePluginProxy) registry.pluginByFormatId("fix.4.4.acme");
        OeThrottleExtension safe = Objects.requireNonNull(proxy.throttleExtension());
        assertThat(safe).isNotSameAs(extension).isSameAs(proxy.throttleExtension());

        OeUserNotificationView notification = mock(OeUserNotificationView.class);
        OeUserResponseView response = mock(OeUserResponseView.class);
        OeUserRequestSink sink = mock(OeUserRequestSink.class);
        byte[] bytes = new byte[16];
        when(extension.encodeUserNotificationBody(notification, bytes, 1)).thenReturn(7)
                .thenThrow(new IllegalStateException("failed"));
        when(extension.encodeUserResponseBody(response, bytes, 2)).thenReturn(8)
                .thenThrow(new AbstractMethodError("missing"));
        assertThat(safe.encodeUserNotificationBody(notification, bytes, 1)).isEqualTo(7);
        assertThat(safe.encodeUserResponseBody(response, bytes, 2)).isEqualTo(8);
        assertThat(safe.encodeUserNotificationBody(notification, bytes, 1)).isEqualTo(-1);
        assertThat(safe.encodeUserResponseBody(response, bytes, 2)).isEqualTo(-1);

        safe.decodeUserRequest(bytes, 3, 4, sink);
        verify(extension).decodeUserRequest(bytes, 3, 4, sink);
        doThrow(new IllegalStateException("failed")).when(extension).decodeUserRequest(bytes, 3, 4, sink);
        safe.decodeUserRequest(bytes, 3, 4, sink);
        assertThat(proxy.errorCount()).isEqualTo(3);
    }

    @Test
    void passesEachPluginItsOwnConfiguration() {
        StubPlugin acme = new StubPlugin("fix.4.4.acme", 1, "FIX.4.4", Optional.empty());
        OeFixPluginRegistry registry = new OeFixPluginRegistry(
                List.of(acme), Map.of("fix.4.4.acme", Map.of("tick", "0.01"), "other", Map.of("x", "y")),
                new Fix44OeStandardPlugin());
        registry.start();

        assertThat(acme.startedWith).containsExactly(Map.entry("tick", "0.01"));
    }

    @Test
    @DisplayName("unknown format id is rejected on lookup")
    void unknownFormatIdIsRejectedOnLookup() {
        OeFixPluginRegistry registry = new OeFixPluginRegistry(List.of(new Fix44OeStandardPlugin()), Map.of(),
                new Fix44OeStandardPlugin());
        registry.start();

        assertThatThrownBy(() -> registry.pluginByFormatId("fix.9.9"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("fix.9.9");
    }

    @Test
    @DisplayName("duplicate identity fails boot naming both plugins")
    void duplicateIdentityFailsBootNamingBothPlugins() {
        OeFixPluginRegistry registry = new OeFixPluginRegistry(
                List.of(new Fix44OeStandardPlugin(),
                        new StubPlugin("fix.4.4.oe.standard", 1, "FIX.4.4", Optional.empty())),
                Map.of(),
                new Fix44OeStandardPlugin());

        assertThatThrownBy(registry::start).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Duplicate").hasMessageContaining("fix.4.4.oe.standard")
                .hasMessageContaining(Fix44OeStandardPlugin.class.getName())
                .hasMessageContaining(StubPlugin.class.getName());
    }

    @Test
    @DisplayName("same format id with a different schema version is a duplicate format id")
    void sameFormatIdWithADifferentSchemaVersionIsADuplicateFormatId() {
        // Lookup is by format id, so two versions of one format cannot both be loaded.
        OeFixPluginRegistry registry = new OeFixPluginRegistry(
                List.of(new StubPlugin("fix.4.4.acme", 1, "FIX.4.4", Optional.empty()),
                        new StubPlugin("fix.4.4.acme", 2, "FIX.4.4", Optional.empty())),
                Map.of(),
                new Fix44OeStandardPlugin());

        assertThatThrownBy(registry::start).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("fix.4.4.acme");
    }

    @Test
    @DisplayName("fixt dialect without an application version fails boot")
    void fixtDialectWithoutAnApplicationVersionFailsBoot() {
        OeFixPluginRegistry registry = new OeFixPluginRegistry(
                List.of(new StubPlugin("fix.5.0sp2.acme", 1, "FIXT.1.1", Optional.empty())), Map.of(),
                new Fix44OeStandardPlugin());

        assertThatThrownBy(registry::start).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("fix.5.0sp2.acme").hasMessageContaining("applVerId");
    }

    @Test
    @DisplayName("application version on a non fixt dialect fails boot")
    void applicationVersionOnANonFixtDialectFailsBoot() {
        OeFixPluginRegistry registry = new OeFixPluginRegistry(
                List.of(new StubPlugin("fix.4.4.acme", 1, "FIX.4.4", Optional.of("9"))), Map.of(),
                new Fix44OeStandardPlugin());

        assertThatThrownBy(registry::start).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("fix.4.4.acme").hasMessageContaining("applVerId");
    }

    @Test
    @DisplayName("fixt dialect with an application version loads")
    void fixtDialectWithAnApplicationVersionLoads() {
        OeFixPluginRegistry registry = new OeFixPluginRegistry(
                List.of(new StubPlugin("fix.5.0sp2.acme", 1, "FIXT.1.1", Optional.of("9"))), Map.of(),
                new Fix44OeStandardPlugin());
        registry.start();

        assertThat(registry.knownFormatIds()).containsExactly("fix.5.0sp2.acme");
    }

    @Test
    @DisplayName("malformed dictionary fails boot naming the plugin")
    void malformedDictionaryFailsBootNamingThePlugin() {
        StubPlugin broken = new StubPlugin("fix.4.4.acme", 1, "FIX.4.4", Optional.empty());
        broken.dictionary = "<fix><unclosed></fix>";
        OeFixPluginRegistry registry = new OeFixPluginRegistry(List.of(broken), Map.of(),
                new Fix44OeStandardPlugin());

        assertThatThrownBy(registry::start).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("fix.4.4.acme").hasMessageContaining("dictionary");
    }

    @Test
    @DisplayName("dictionary with the wrong root fails boot")
    void dictionaryWithTheWrongRootFailsBoot() {
        StubPlugin broken = new StubPlugin("fix.4.4.acme", 1, "FIX.4.4", Optional.empty());
        broken.dictionary = "<sbe/>";
        OeFixPluginRegistry registry = new OeFixPluginRegistry(List.of(broken), Map.of(),
                new Fix44OeStandardPlugin());

        assertThatThrownBy(registry::start).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("fix.4.4.acme").hasMessageContaining("<fix>");
    }

    @Test
    @DisplayName("invalid plugin fails boot before any plugin is started")
    void invalidPluginFailsBootBeforeAnyPluginIsStarted() {
        StubPlugin good = new StubPlugin("fix.4.4.good", 1, "FIX.4.4", Optional.empty());
        StubPlugin broken = new StubPlugin("fix.4.4.broken", 1, "FIX.4.4", Optional.empty());
        broken.dictionary = "not xml";
        OeFixPluginRegistry registry = new OeFixPluginRegistry(List.of(good, broken), Map.of(),
                new Fix44OeStandardPlugin());

        assertThatThrownBy(registry::start).isInstanceOf(IllegalStateException.class);
        assertThat(lifecycle).isEmpty();
    }

    @Test
    @DisplayName("plugin that throws on start fails boot and stops the plugins already started")
    void pluginThatThrowsOnStartFailsBootAndStopsThePluginsAlreadyStarted() {
        StubPlugin first = new StubPlugin("fix.4.4.first", 1, "FIX.4.4", Optional.empty());
        StubPlugin failing = new StubPlugin("fix.4.4.failing", 1, "FIX.4.4", Optional.empty());
        failing.failStart = true;
        OeFixPluginRegistry registry = new OeFixPluginRegistry(List.of(first, failing), Map.of(),
                new Fix44OeStandardPlugin());

        assertThatThrownBy(registry::start).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("fix.4.4.failing").hasMessageContaining("start()");
        assertThat(lifecycle).containsExactly("start fix.4.4.first", "start fix.4.4.failing", "stop fix.4.4.first");
    }

    @Test
    @DisplayName("stop stops every plugin even if one throws")
    void stopStopsEveryPluginEvenIfOneThrows() {
        StubPlugin first = new StubPlugin("fix.4.4.first", 1, "FIX.4.4", Optional.empty());
        first.failStop = true;
        StubPlugin second = new StubPlugin("fix.4.4.second", 1, "FIX.4.4", Optional.empty());
        OeFixPluginRegistry registry = new OeFixPluginRegistry(List.of(first, second), Map.of(),
                new Fix44OeStandardPlugin());
        registry.start();
        lifecycle.clear();

        registry.stop();

        assertThat(lifecycle).containsExactly("stop fix.4.4.first", "stop fix.4.4.second");
    }

    @Test
    @DisplayName("T-0182: drop copy's plugin starts and stops last, with no settings, and no lookup finds it, even "
            + "with the format id of a loaded one")
    void dropCopysPluginStartsAndStopsLastAndNoLookupFindsIt() {
        StubPlugin loaded = new StubPlugin("fix.4.4.same", 1, "FIX.4.4", Optional.empty());
        StubPlugin dropCopy = new StubPlugin("fix.4.4.same", 1, "FIX.4.4", Optional.empty());
        OeFixPluginRegistry registry = new OeFixPluginRegistry(List.of(loaded),
                Map.of("fix.4.4.same", Map.of("tick", "0.01")), dropCopy);
        registry.start();
        registry.stop();

        assertThat(lifecycle).containsExactly("start fix.4.4.same", "start fix.4.4.same", "stop fix.4.4.same",
                "stop fix.4.4.same");
        assertThat(loaded.startedWith).containsExactly(Map.entry("tick", "0.01"));
        assertThat(dropCopy.startedWith).isEmpty();
        assertThat(registry.loadedManifests()).hasSize(1);
        assertThat(registry.pluginByFormatId("fix.4.4.same")).isNotSameAs(registry.dropCopyPlugin());

        StubPlugin only = new StubPlugin("fix.4.4.only", 1, "FIX.4.4", Optional.empty());
        OeFixPluginRegistry other = new OeFixPluginRegistry(List.of(loaded), Map.of(), only);
        other.start();
        assertThat(other.knownFormatIds()).containsExactly("fix.4.4.same");
        assertThat(other.dropCopyPlugin()).isInstanceOf(SafeOePluginProxy.class);
    }

    @Test
    @DisplayName("T-0182: drop copy's plugin failing to start fails boot with the same text, and stops the others")
    void dropCopysPluginFailingToStartFailsBoot() {
        StubPlugin loaded = new StubPlugin("fix.4.4.first", 1, "FIX.4.4", Optional.empty());
        StubPlugin dropCopy = new StubPlugin("fix.4.4.drop", 1, "FIX.4.4", Optional.empty());
        dropCopy.failStart = true;
        OeFixPluginRegistry registry = new OeFixPluginRegistry(List.of(loaded), Map.of(), dropCopy);

        assertThatThrownBy(registry::start).isInstanceOf(IllegalStateException.class)
                .hasMessage("oe-fix plugin 'fix.4.4.drop' threw on start(): java.lang.IllegalArgumentException: "
                        + "bad config");
        assertThat(lifecycle).containsExactly("start fix.4.4.first", "start fix.4.4.drop", "stop fix.4.4.first");
    }

    /// A minimal dialect plugin whose identity, dictionary and failures a test sets.
    private final class StubPlugin implements OeFixFormatPlugin {
        private final OePluginManifest manifest;
        private String dictionary = VALID_DICTIONARY;
        private boolean failStart;
        private boolean failStop;
        private boolean failEncode;
        private boolean declaresExtension;
        private @Nullable OeThrottleExtension extension;
        private Map<String, String> startedWith = Map.of();

        StubPlugin(final String formatId, final int schemaVersion, final String beginString,
                   final Optional<String> applVerId) {
            this.manifest = new OePluginManifest(formatId, schemaVersion, beginString, Optional.empty(),
                    applVerId, 0);
        }

        @Override
        public OePluginManifest manifest() {
            return manifest;
        }

        @Override
        public InputStream dictionarySource() {
            return new ByteArrayInputStream(dictionary.getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public OeCapabilities capabilities() {
            return new OeCapabilities(Set.of("D"), Set.of("8"), declaresExtension);
        }

        @Override
        public void start(final OeStartupContext ctx) {
            lifecycle.add("start " + manifest.formatId());
            if (failStart) {
                throw new IllegalArgumentException("bad config");
            }
            startedWith = ctx.pluginConfig();
        }

        @Override
        public void stop() {
            lifecycle.add("stop " + manifest.formatId());
            if (failStop) {
                throw new IllegalStateException("stop failed");
            }
        }

        @Override
        public boolean decodeApplicationMessage(final long msgType, final byte[] buf, final int offset,
                                                final int length, final OeRequestSink sink) {
            return false;
        }

        @Override
        public int encodeExecutionReportBody(final OeExecReportView view, final byte[] out, final int offset) {
            if (failEncode) {
                throw new IllegalStateException("encode failed");
            }
            return 0;
        }

        @Override
        public int encodeOrderCancelRejectBody(final OeCancelRejectView view, final byte[] out, final int offset) {
            return 0;
        }

        @Override
        public int encodeBusinessRejectBody(final OeRejectView view, final byte[] out, final int offset) {
            return 0;
        }

        @Override
        public int encodeMassCancelReportBody(final OeMassCancelReportView view, final byte[] out,
                final int offset) {
            return -1;
        }

        @Override
        public @Nullable OeThrottleExtension throttleExtension() {
            return extension;
        }

        @Override
        public String pluginApiVersion() {
            return PluginApiVersion.CURRENT;
        }
    }
}
