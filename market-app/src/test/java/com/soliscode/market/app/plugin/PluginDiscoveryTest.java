/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.plugin;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Predicate;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin;
import com.soliscode.market.api.plugin.PluginApiVersion;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0413 (ADR 051 §2, §3): discovery through the plugin class loader, the version check on enabled
/// plugins, and the refusal of a plugin that does not link against the venue's API.
@Tag("unit")
class PluginDiscoveryTest {

    private static final ClassLoader VENUE = PluginDiscoveryTest.class.getClassLoader();

    @TempDir
    Path dir;

    @Test
    @DisplayName("the class path's and the directory's plugins are found and one for this version loads")
    void theClassPathsAndTheDirectorysPluginsAreFoundAndOneForThisVersionLoads() throws IOException {
        List<OeFixFormatPlugin> found = discover(TestOePlugins.Current.class, id -> true);
        assertThat(found).extracting(p -> p.manifest().formatId()).contains("test.current", "fix.4.4.oe.standard");
        assertThat(found).filteredOn(p -> p.manifest().formatId().equals("fix.4.4.oe.standard"))
                .extracting(OeFixFormatPlugin::pluginApiVersion).containsExactly(PluginApiVersion.CURRENT);
    }

    @Test
    @DisplayName("T-0585: any other version is told to be rebuilt, and a disabled plugin is not checked")
    void anyOtherVersionIsToldToBeRebuiltAndADisabledPluginIsNotChecked() throws IOException {
        for (final Other plugin : List.of(new Other(TestOePlugins.Older.class, "test.older", "8.0.0"),
                new Other(TestOePlugins.Newer.class, "test.newer", "0.1.99"),
                new Other(TestOePlugins.Malformed.class, "test.malformed", "not a version"))) {
            assertThatThrownBy(() -> discover(plugin.type(), on -> true)).isInstanceOf(IllegalStateException.class)
                    .hasMessage(rebuild("'" + plugin.id() + "' (" + plugin.type().getName() + ", "
                            + jar(plugin.type()) + ")", "it declares plugin API version " + plugin.declared()));
            assertThat(discover(plugin.type(), on -> !on.startsWith("test."))).extracting(p -> p.manifest().formatId())
                    .doesNotContain(plugin.id()).contains("fix.4.4.oe.standard");
        }
    }

    @Test
    @DisplayName("a plugin that cannot answer its version is told to be rebuilt, unless it is off")
    void aPluginThatCannotAnswerItsVersionIsToldToBeRebuiltUnlessItIsOff() throws IOException {
        assertThatThrownBy(() -> discover(TestOePlugins.Undeclared.class, on -> true))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage(rebuild(named(TestOePlugins.Undeclared.class),
                        "java.lang.AbstractMethodError: pluginApiVersion()"))
                .hasCauseInstanceOf(AbstractMethodError.class);
        assertThat(discover(TestOePlugins.Undeclared.class, on -> !on.startsWith("test."))).isNotEmpty();
    }

    @Test
    @DisplayName("a provider that cannot be instantiated is told to be rebuilt, even when it is off")
    void aProviderThatCannotBeInstantiatedIsToldToBeRebuiltEvenWhenItIsOff() throws IOException {
        Path jar = TestPluginJars.serviceJar(dir.resolve("missing.jar"), OeFixFormatPlugin.class,
                "com.example.NoSuchPlugin");
        try (PluginClassLoader plugins = PluginClassLoader.open(dir, VENUE)) {
            for (final boolean on : new boolean[] {true, false}) {
                assertThatThrownBy(() -> discover(plugins, id -> on))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessage(rebuild("declared in [jar:" + jar.toUri().toURL() + "!/META-INF/services/"
                                + OeFixFormatPlugin.class.getName() + "]", "java.util.ServiceConfigurationError: "
                                + OeFixFormatPlugin.class.getName()
                                + ": Provider com.example.NoSuchPlugin not found"))
                        .hasCauseInstanceOf(java.util.ServiceConfigurationError.class);
            }
        }
    }

    @Test
    @DisplayName("a plugin whose manifest or version does not link is told to be rebuilt, naming its class and jar")
    void aPluginWhoseManifestOrVersionDoesNotLinkIsToldToBeRebuilt() throws IOException {
        assertThatThrownBy(() -> discover(TestOePlugins.VersionUnlinked.class, id -> true))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage(rebuild(named(TestOePlugins.VersionUnlinked.class), "java.lang.NoSuchMethodError: "
                        + "com.soliscode.market.api.plugin.PluginApiVersion.future()"))
                .hasCauseInstanceOf(LinkageError.class);
        // its format id is not known until its manifest is read, so switching it off does not help
        for (final boolean on : new boolean[] {true, false}) {
            assertThatThrownBy(() -> discover(TestOePlugins.ManifestUnlinked.class, id -> on))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage(rebuild(named(TestOePlugins.ManifestUnlinked.class),
                            "java.lang.NoClassDefFoundError: com/soliscode/market/api/fixoe/spi/OeFutureType"))
                    .hasCauseInstanceOf(LinkageError.class);
        }
    }

    private static String rebuild(final String plugin, final String why) {
        return "Start-up refused. Plugin " + plugin + " does not work with plugin API " + PluginApiVersion.CURRENT
                + ": " + why + ". Rebuild it for API " + PluginApiVersion.CURRENT + ".";
    }

    private static String named(final Class<?> plugin) {
        return plugin.getName() + " (" + jar(plugin) + ")";
    }

    private static String jar(final Class<?> plugin) {
        return PluginApiCompatibility.jarOf(plugin);
    }

    private List<OeFixFormatPlugin> discover(final Class<?> provider, final Predicate<String> on)
            throws IOException {
        TestPluginJars.serviceJar(dir.resolve("plugin.jar"), OeFixFormatPlugin.class, provider.getName());
        try (PluginClassLoader plugins = PluginClassLoader.open(dir, VENUE)) {
            return discover(plugins, on);
        }
    }

    private static List<OeFixFormatPlugin> discover(final PluginClassLoader plugins,
            final Predicate<String> on) {
        return PluginDiscovery.discover(OeFixFormatPlugin.class, plugins, p -> p.manifest().formatId(),
                OeFixFormatPlugin::pluginApiVersion, on);
    }

    /// A test plugin that declares another version: its class, format id and declared version.
    private record Other(Class<?> type, String id, String declared) {
    }
}
