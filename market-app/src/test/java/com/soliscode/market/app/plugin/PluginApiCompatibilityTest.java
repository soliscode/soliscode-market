/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.plugin;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.soliscode.market.api.plugin.PluginApiVersion;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0585 (ADR 051 §2): before the plugin API's 1.0 a venue loads only a plugin that declares exactly
/// its own version; any other refuses start-up, naming the plugin and both versions, and says to
/// rebuild it.
@Tag("unit")
class PluginApiCompatibilityTest {

    @Test
    @DisplayName("a plugin that declares the venue's own version loads")
    void aPluginThatDeclaresTheVenuesOwnVersionLoads() {
        assertThatCode(() -> PluginApiCompatibility.check("fmt", String.class, "0.1.4", "0.1.4"))
                .doesNotThrowAnyException();
        assertThatCode(() -> PluginApiCompatibility.check("fmt", String.class, PluginApiVersion.CURRENT))
                .doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.1.3", "0.1.5", "0.1.0", "0.2.4", "1.0.0", "8.0.0", "0.1.04", "0.1.4 ", "", "0.1",
        "0.1.4-SNAPSHOT", "x"})
    @DisplayName("a plugin that declares any other version refuses start up, naming both, and is told to rebuild")
    void aPluginThatDeclaresAnyOtherVersionRefusesStartUp(final String declared) {
        assertThatThrownBy(() -> PluginApiCompatibility.check("acme.oe", String.class, declared, "0.1.4"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Start-up refused. Plugin 'acme.oe' (java.lang.String, an unknown location) does not"
                        + " work with plugin API 0.1.4: it declares plugin API version " + declared
                        + ". Rebuild it for API 0.1.4.");
    }

    @Test
    @DisplayName("a plugin that declares no version refuses start up against the artifact's own version")
    void aPluginThatDeclaresNoVersionRefusesStartUp() {
        assertThatThrownBy(() -> PluginApiCompatibility.check("acme.oe", String.class, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Start-up refused. Plugin 'acme.oe' (java.lang.String, an unknown location) does not"
                        + " work with plugin API " + PluginApiVersion.CURRENT + ": it declares plugin API version"
                        + " null. Rebuild it for API " + PluginApiVersion.CURRENT + ".");
    }

    @Test
    @DisplayName("the message names where a class came from")
    void theMessageNamesWhereAClassCameFrom() {
        assertThatThrownBy(() -> PluginApiCompatibility.check("fmt", PluginApiCompatibilityTest.class, "9.0.0"))
                .hasMessageContaining("test-classes");
        assertThatThrownBy(() -> PluginApiCompatibility.check("fmt", String.class, "9.0.0"))
                .hasMessageContaining("an unknown location");
    }
}
