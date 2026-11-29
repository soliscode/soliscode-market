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
    @DisplayName("the class path's and the directory's plugins are found and an undeclared one loads as 1.0.0")
    void theClassPathsAndTheDirectorysPluginsAreFoundAndAnUndeclaredOneLoadsAs100() throws IOException {
        List<OeFixFormatPlugin> found = discover(TestOePlugins.Undeclared.class, id -> true);
        assertThat(found).extracting(p -> p.manifest().formatId()).contains("test.undeclared", "fix.4.4.oe.standard");
        assertThat(found).filteredOn(p -> p.manifest().formatId().equals("fix.4.4.oe.standard"))
                .extracting(OeFixFormatPlugin::pluginApiVersion).containsExactly(PluginApiVersion.CURRENT);
    }

    @Test
    @DisplayName("an incompatible version refuses start up and a disabled plugin is not checked")
    void anIncompatibleVersionRefusesStartUpAndADisabledPluginIsNotChecked() throws IOException {
        for (final Class<?> plugin : List.of(TestOePlugins.NextMajor.class, TestOePlugins.NewerMinor.class)) {
            assertThatThrownBy(() -> discover(plugin, id -> true))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(plugin.getName())
                    .hasMessageContaining("this venue's " + PluginApiVersion.CURRENT);
            List<OeFixFormatPlugin> found = discover(plugin, id -> !id.startsWith("test."));
            assertThat(found).extracting(p -> p.manifest().formatId()).doesNotContain("test.next.major",
                    "test.newer.minor").contains("fix.4.4.oe.standard");
        }
    }

    @Test
    @DisplayName("a provider that cannot be instantiated refuses start up naming the directory's jars and the version")
    void aProviderThatCannotBeInstantiatedRefusesStartUpNamingTheDirectorysJarsAndTheVersion() throws IOException {
        Path jar = TestPluginJars.serviceJar(dir.resolve("missing.jar"), OeFixFormatPlugin.class,
                "com.example.NoSuchPlugin");
        try (PluginClassLoader plugins = PluginClassLoader.open(dir, VENUE)) {
            assertThatThrownBy(() -> discover(plugins, id -> true))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("does not load against this venue's plugin API "
                            + PluginApiVersion.CURRENT)
                    .hasMessageContaining(jar.toString())
                    .hasMessageContaining("declared in [jar:" + jar.toUri().toURL() + "!/META-INF/services/"
                            + OeFixFormatPlugin.class.getName() + "]")
                    .hasCauseInstanceOf(Throwable.class);
        }
    }

    @Test
    @DisplayName("a plugin whose manifest or version does not link refuses start up naming its class and jar")
    void aPluginWhoseManifestOrVersionDoesNotLinkRefusesStartUpNamingItsClassAndJar() throws IOException {
        for (final Class<?> plugin : List.of(TestOePlugins.ManifestUnlinked.class,
                TestOePlugins.VersionUnlinked.class)) {
            assertThatThrownBy(() -> discover(plugin, id -> true))
                    .as(plugin.getSimpleName())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("plugin " + plugin.getName() + " (")
                    .hasMessageContaining("test-classes")
                    .hasMessageContaining("does not load against this venue's plugin API "
                            + PluginApiVersion.CURRENT)
                    .hasCauseInstanceOf(LinkageError.class);
        }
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
}
