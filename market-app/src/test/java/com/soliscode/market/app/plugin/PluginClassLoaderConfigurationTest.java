/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.plugin;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assumptions.assumeThat;

/// T-0413 (ADR 051 §3): `market.plugins.directory` and the class loader over its jars.
@Tag("unit")
class PluginClassLoaderConfigurationTest {

    private static final ClassLoader VENUE = PluginClassLoaderConfigurationTest.class.getClassLoader();

    @TempDir
    Path dir;

    @Test
    @DisplayName("unset the venue's own class loader is used and closing does nothing")
    void unsetTheVenuesOwnClassLoaderIsUsedAndClosingDoesNothing() throws IOException {
        PluginsProperties properties = bind(Map.of());
        assertThat(properties.directoryPath()).isNull();
        assertThat(bind(Map.of("market.plugins.directory", " ")).directoryPath()).as("blank").isNull();
        PluginClassLoader plugins = new PluginClassLoaderConfiguration().pluginClassLoader(properties);
        assertThat(plugins.loader()).isSameAs(PluginClassLoaderConfiguration.class.getClassLoader());
        assertThat(plugins.jars()).isEmpty();
        assertThat(plugins.fromDirectory(String.class)).isFalse();
        plugins.close();
        assertThat(plugins.loader().getResource("META-INF/MANIFEST.MF")).isNotNull();
    }

    @Test
    @DisplayName("unset the start up thread's context class loader is used, as discovery did before")
    void unsetTheStartUpThreadsContextClassLoaderIsUsedAsDiscoveryDidBefore() throws IOException {
        Path jar = TestPluginJars.serviceJar(dir.resolve("embedded.jar"), OeFixFormatPlugin.class,
                TestOePlugins.Undeclared.class.getName());
        Thread thread = Thread.currentThread();
        ClassLoader before = thread.getContextClassLoader();
        try (URLClassLoader embedding = new URLClassLoader(new URL[] {jar.toUri().toURL()}, VENUE)) {
            thread.setContextClassLoader(embedding);
            PluginClassLoader plugins = new PluginClassLoaderConfiguration().pluginClassLoader(bind(Map.of()));
            assertThat(plugins.loader()).isSameAs(embedding);
            List<String> formatIds = new ArrayList<>();
            for (final OeFixFormatPlugin plugin : ServiceLoader.load(OeFixFormatPlugin.class, plugins.loader())) {
                formatIds.add(plugin.manifest().formatId());
            }
            assertThat(formatIds).contains("test.undeclared");
        } finally {
            thread.setContextClassLoader(before);
        }
    }

    @Test
    @DisplayName("the setting binds a file system path, a relative one against the working directory")
    void theSettingBindsAFileSystemPathARelativeOneAgainstTheWorkingDirectory() {
        assertThat(bind(Map.of("market.plugins.directory", dir.toString())).directoryPath()).isEqualTo(dir);
        // "META-INF" exists on the class path: a relative value is still not read as a class-path resource.
        assertThat(bind(Map.of("market.plugins.directory", "META-INF")).directoryPath())
                .isEqualTo(Path.of("META-INF"));
    }

    @Test
    @DisplayName("a missing path or a file refuses start up naming the setting")
    void aMissingPathOrAFileRefusesStartUpNamingTheSetting() throws IOException {
        Path file = Files.writeString(dir.resolve("plain.txt"), "x");
        for (final Path path : List.of(dir.resolve("missing"), file)) {
            assertThatThrownBy(() -> PluginClassLoader.open(path, VENUE))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("market.plugins.directory = '" + path + "'")
                    .hasMessageContaining("start-up refused");
        }
    }

    @Test
    @DisplayName("an unreadable directory refuses start up")
    void anUnreadableDirectoryRefusesStartUp() throws IOException {
        Path locked = Files.createDirectory(dir.resolve("locked"));
        Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("-wx------"));
        try {
            assumeThat(Files.isReadable(locked)).as("not running as a user that reads everything").isFalse();
            assertThatThrownBy(() -> PluginClassLoader.open(locked, VENUE))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("not a readable directory");
        } finally {
            Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("rwx------"));
        }
    }

    @Test
    @DisplayName("a jar that cannot be opened refuses start up naming it")
    void aJarThatCannotBeOpenedRefusesStartUpNamingIt() throws IOException {
        Path corrupt = Files.writeString(dir.resolve("broken.jar"), "not a zip", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> PluginClassLoader.open(dir, VENUE))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(corrupt + " cannot be opened as a jar");
    }

    @Test
    @DisplayName("a jar that is a broken link refuses start up naming it")
    void aJarThatIsABrokenLinkRefusesStartUpNamingIt() throws IOException {
        Path link = Files.createSymbolicLink(dir.resolve("vendor.jar"), dir.resolve("gone/vendor.jar"));
        assertThatThrownBy(() -> PluginClassLoader.open(dir, VENUE))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(link + " is not a readable file");
    }

    @Test
    @DisplayName("a jar whose manifest has a class path refuses start up")
    void aJarWhoseManifestHasAClassPathRefusesStartUp() throws IOException {
        Path jar = TestPluginJars.jar(dir.resolve("reaching.jar"), "../elsewhere/dep.jar", Map.of());
        assertThatThrownBy(() -> PluginClassLoader.open(dir, VENUE))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("the manifest of " + jar + " has a Class-Path");
    }

    @Test
    @DisplayName("an empty directory gives a loader with no jars")
    void anEmptyDirectoryGivesALoaderWithNoJars() throws IOException {
        try (PluginClassLoader plugins = PluginClassLoader.open(dir, VENUE)) {
            assertThat(plugins.jars()).isEmpty();
            assertThat(plugins.loader().getParent()).isSameAs(VENUE);
        }
    }

    @Test
    @DisplayName("only the jars directly in the directory are loaded in name order")
    void onlyTheJarsDirectlyInTheDirectoryAreLoadedInNameOrder() throws IOException {
        Path b = TestPluginJars.jar(dir.resolve("b.jar"), null, Map.of("b.txt", "b"));
        Path a = TestPluginJars.jar(dir.resolve("a.jar"), null, Map.of("a.txt", "a"));
        Files.writeString(dir.resolve("notes.txt"), "not a jar");
        Path nested = Files.createDirectory(dir.resolve("nested.jar"));
        TestPluginJars.jar(nested.resolve("c.jar"), null, Map.of("c.txt", "c"));
        try (PluginClassLoader plugins = PluginClassLoader.open(dir, VENUE)) {
            assertThat(plugins.jars()).containsExactly(a, b);
            assertThat(plugins.loader().getResource("a.txt")).isNotNull();
            assertThat(plugins.loader().getResource("c.txt")).as("a subdirectory's jar").isNull();
        }
    }

    @Test
    @DisplayName("a provider in a directory jar is discovered and the venue's are too")
    void aProviderInADirectoryJarIsDiscoveredAndTheVenuesAreToo() throws IOException {
        TestPluginJars.serviceJar(dir.resolve("p.jar"), OeFixFormatPlugin.class,
                TestOePlugins.Undeclared.class.getName());
        try (PluginClassLoader plugins = PluginClassLoader.open(dir, VENUE)) {
            List<String> formatIds = new ArrayList<>();
            for (final OeFixFormatPlugin plugin : ServiceLoader.load(OeFixFormatPlugin.class, plugins.loader())) {
                formatIds.add(plugin.manifest().formatId());
            }
            assertThat(formatIds).contains("test.undeclared", "fix.4.4.oe.standard");
        }
    }

    @Test
    @DisplayName("a jar declaring an SBE plugin is loaded with a warning")
    void aJarDeclaringAnSbePluginIsLoadedWithAWarning() throws IOException {
        Path jar = TestPluginJars.jar(dir.resolve("sbe.jar"), null,
                Map.of("META-INF/services/com.soliscode.market.marketdata.spi.MdSbeFormatPlugin", "x.Y\n"));
        try (PluginClassLoader plugins = PluginClassLoader.open(dir, VENUE)) {
            assertThat(plugins.jars()).containsExactly(jar);
        }
    }

    @Test
    @DisplayName("close closes the directory's jars")
    void closeClosesTheDirectorysJars() throws IOException {
        TestPluginJars.jar(dir.resolve("a.jar"), null, Map.of("a.txt", "a"));
        PluginClassLoader plugins = PluginClassLoader.open(dir, VENUE);
        assertThat(plugins.loader().getResource("a.txt")).isNotNull();
        plugins.close();
        assertThat(plugins.loader().getResource("a.txt")).isNull();
    }

    private static PluginsProperties bind(final Map<String, String> source) {
        return new Binder(new MapConfigurationPropertySource(source))
                .bindOrCreate("market.plugins", PluginsProperties.class);
    }
}
