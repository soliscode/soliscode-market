/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.plugin;

import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;
import java.util.Properties;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.fixmd.spi.MdFixFormatPlugin;
import com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0413 (ADR 051 §2): the plugin API's version is one version everywhere it is written, and a
/// plugin that does not declare one declares 1.0.0.
@Tag("unit")
class PluginApiVersionTest {

    @Test
    @DisplayName("CURRENT, the module's Maven version and the root POM's property are one version")
    void currentTheModulesMavenVersionAndTheRootPomsPropertyAreOneVersion() throws IOException {
        Properties built = new Properties();
        try (InputStream in = Objects.requireNonNull(
                getClass().getResourceAsStream("/plugin-api-version.properties"), "plugin-api-version.properties")) {
            built.load(in);
        }
        assertThat(built.getProperty("version")).as("market-plugin-api's <version>")
                .isEqualTo(PluginApiVersion.CURRENT);
        assertThat(built.getProperty("root-property")).as("the root POM's market-plugin-api.version")
                .isEqualTo(PluginApiVersion.CURRENT);
        assertThat(PluginApiVersion.CURRENT).matches("\\d+\\.\\d+\\.\\d+");
    }

    @Test
    @DisplayName("CURRENT is a compile time constant, so a plugin holds the version it was compiled against")
    void currentIsACompileTimeConstantSoAPluginHoldsTheVersionItWasCompiledAgainst() {
        // A case label must be a compile-time constant: if CURRENT were set at run time (from Maven
        // metadata, say), this would not compile, and a plugin would answer the venue's version.
        String declared = PluginApiVersion.CURRENT;
        boolean constant = switch (declared) {
            case PluginApiVersion.CURRENT -> true;
            default -> false;
        };
        assertThat(constant).isTrue();
    }

    @Test
    @DisplayName("a plugin that does not override pluginApiVersion declares 1.0.0")
    void aPluginThatDoesNotOverridePluginApiVersionDeclares100() throws NoSuchMethodException {
        assertThat(PluginApiVersion.BASELINE).isEqualTo("1.0.0");
        for (final Class<?> plugin : new Class<?>[] {OeFixFormatPlugin.class, MdFixFormatPlugin.class}) {
            assertThat(plugin.getMethod("pluginApiVersion").isDefault()).as(plugin.getSimpleName()).isTrue();
        }
        OeFixFormatPlugin undeclared = (OeFixFormatPlugin) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {OeFixFormatPlugin.class},
                (proxy, method, args) -> java.lang.reflect.InvocationHandler.invokeDefault(proxy, method, args));
        assertThat(undeclared.pluginApiVersion()).isEqualTo(PluginApiVersion.BASELINE);
    }
}
