/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.adminui;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.Manifest;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.Version;
import com.soliscode.webui.plugin.host.discovery.DiscoveredPlugin;
import com.soliscode.webui.plugin.host.discovery.PluginDiscovery;
import com.soliscode.webui.plugin.host.discovery.PluginRegistry;

import static org.assertj.core.api.Assertions.assertThat;

/// Packaging IT for the shaded `-plugin` jar (T-0186). Runs at `verify` against the jar the build
/// actually produced, and checks what can be checked before any plugin exists: the manifest carries
/// the SPI version the host compares against each plugin's `PluginDescriptor`, and the SPI itself is
/// not bundled (the host's child-first loader must link its own copy).
///
/// The host-side half (T-0198, with the first plugin): the jar is loaded through the host's real
/// `PluginDiscovery` — manifest header, `META-INF/services` entry, public no-arg constructor, and
/// child-first isolation — and every discovered plugin's descriptor SPI version must equal the
/// manifest's (the host's equality rule).
class AdminUiPluginJarIT {

    private static final String MANIFEST_SPI_VERSION = "SolisCode-SPI-Version";
    private static final List<String> SPI_PACKAGES = List.of(
            "com/soliscode/webui/datasource/spi/", "com/soliscode/webui/common/");

    @TempDir
    Path pluginDir;

    @Test
    @DisplayName("plugin jar carries the spi version and bundles no spi classes")
    void pluginJarCarriesTheSpiVersionAndBundlesNoSpiClasses() throws Exception {
        Path jar = Path.of(System.getProperty("admin-ui.plugin.jar"));
        String expectedSpiVersion = System.getProperty("solis.spi.version");
        assertThat(jar).as("shaded -plugin jar built by maven-shade").exists();
        assertThat(expectedSpiVersion).isNotBlank();

        try (JarFile file = new JarFile(jar.toFile())) {
            Manifest manifest = file.getManifest();
            assertThat(manifest).isNotNull();
            assertThat(manifest.getMainAttributes().getValue(MANIFEST_SPI_VERSION))
                    .isEqualTo(expectedSpiVersion);

            List<String> entries = file.stream().map(JarEntry::getName).toList();
            assertThat(entries).noneMatch(name -> SPI_PACKAGES.stream().anyMatch(name::startsWith));
            assertThat(entries).noneMatch(name -> name.matches("META-INF/[^/]+\\.(SF|DSA|RSA)"));
            assertThat(entries).as("compile-scope market modules are shaded in")
                    .anyMatch(name -> name.startsWith("com/soliscode/market/api/"));
            assertThat(entries).as("the venue plugin's embedded feed core and Chronicle are shaded in (T-0198)")
                    .anyMatch(name -> name.startsWith("com/soliscode/market/eventfeed/"))
                    .anyMatch(name -> name.startsWith("net/openhft/chronicle/queue/"));
            assertThat(entries).as("the SLF4J API is left to the host, so the core logs into the server's logging")
                    .doesNotContain("org/slf4j/Logger.class", "org/slf4j/LoggerFactory.class");
            assertThat(entries).contains("META-INF/services/com.soliscode.webui.datasource.spi.DataSourcePlugin",
                    "META-INF/services/com.soliscode.webui.datasource.spi.ActionPlugin");
        }
        assertThat(Files.size(jar)).isPositive();
    }

    @Test
    @DisplayName("the host discovers the venue plugin with a descriptor matching the manifest")
    void theHostDiscoversTheVenuePluginWithADescriptorMatchingTheManifest() throws Exception {
        Path jar = Path.of(System.getProperty("admin-ui.plugin.jar"));
        Version manifestVersion = Version.parse(System.getProperty("solis.spi.version"));
        Files.copy(jar, pluginDir.resolve(jar.getFileName()), StandardCopyOption.REPLACE_EXISTING);

        PluginRegistry registry = PluginDiscovery.discover(pluginDir);

        assertThat(registry.all()).isNotEmpty();
        Version manifestActionVersion = Version.parse(System.getProperty("solis.action.spi.version"));
        for (final DiscoveredPlugin plugin : registry.all()) {
            if (plugin.servesData()) {
                assertThat(plugin.descriptor().spiVersion()).as(plugin.pluginId()).isEqualTo(manifestVersion);
            }
            if (plugin.servesActions()) {
                assertThat(plugin.descriptor().actionSpiVersion()).as(plugin.pluginId())
                        .isEqualTo(manifestActionVersion);
            }
        }
        DiscoveredPlugin venue = registry.find(VenueDataSourcePlugin.PLUGIN_ID).orElseThrow();
        assertThat(venue.servesData()).isTrue();
        assertThat(venue.descriptor().capabilities()).contains(Capability.SUBSCRIBE, Capability.SNAPSHOT);
        assertThat(venue.pluginClass().getClassLoader())
                .as("loaded from the jar in its own child-first loader, not the test classpath")
                .isNotSameAs(VenueDataSourcePlugin.class.getClassLoader());
        assertThat(venue.asDataSource().descriptor().pluginId()).isEqualTo(VenueDataSourcePlugin.PLUGIN_ID);

        // T-0195: the admin command plugin, an action-only plugin in the same jar.
        DiscoveredPlugin commands = registry.find(AdminCommandPlugin.PLUGIN_ID).orElseThrow();
        assertThat(commands.servesActions()).isTrue();
        assertThat(commands.servesData()).isFalse();
    }
}
