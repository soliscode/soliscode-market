package com.soliscode.market.adminui;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.Manifest;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Packaging IT for the shaded `-plugin` jar (T-0186). Runs at `verify` against the jar the build
/// actually produced, and checks what can be checked before any plugin exists: the manifest carries
/// the SPI version the host compares against each plugin's `PluginDescriptor`, and the SPI itself is
/// not bundled (the host's child-first loader must link its own copy).
///
/// The host-side half — loading the jar through `PluginDiscovery` and asserting the manifest version
/// equals every plugin's descriptor version — needs the first plugin and is added by T-0198.
class AdminUiPluginJarIT {

    private static final String MANIFEST_SPI_VERSION = "SolisCode-SPI-Version";
    private static final List<String> SPI_PACKAGES = List.of(
            "com/soliscode/webui/datasource/spi/", "com/soliscode/webui/common/");

    @Test
    void pluginJar_carriesTheSpiVersion_andBundlesNoSpiClasses() throws Exception {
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
        }
        assertThat(Files.size(jar)).isPositive();
    }
}
