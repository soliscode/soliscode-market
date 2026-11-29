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

/// T-0413 (ADR 051 §2): a venue on plugin API `M.n.p` loads a plugin declaring `M.m.q` with
/// `m ≤ n`; anything else refuses start-up, with a message naming the plugin and both versions.
@Tag("unit")
class PluginApiCompatibilityTest {

    @ParameterizedTest
    @ValueSource(strings = {"1.0.0", "1.1.0", "1.1.7", "1.3.0", "1.3.9", "1.0.12", "1.1.2147483648",
            "1.3.99999999999999999999"})
    @DisplayName("the same major and a minor no newer load, whatever the patch")
    void theSameMajorAndAMinorNoNewerLoadWhateverThePatch(final String declared) {
        assertThatCode(() -> PluginApiCompatibility.check("fmt", String.class, declared, "1.3.2"))
                .doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"1.4.0", "2.0.0", "0.9.0", "2.3.2"})
    @DisplayName("a newer minor or another major refuses start up naming both versions")
    void aNewerMinorOrAnotherMajorRefusesStartUpNamingBothVersions(final String declared) {
        assertThatThrownBy(() -> PluginApiCompatibility.check("acme.oe", String.class, declared, "1.3.2"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("'acme.oe'")
                .hasMessageContaining("java.lang.String")
                .hasMessageContaining("declares plugin API version " + declared)
                .hasMessageContaining("this venue's 1.3.2")
                .hasMessageContaining("start-up refused");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "1", "1.1", "1.1.0.0", "1.x.0", "1..0", "-1.0.0", "1.0.0-SNAPSHOT", " 1.0.0",
            "1.9999999999.0", "1.١.0"})
    @DisplayName("a malformed version refuses start up")
    void aMalformedVersionRefusesStartUp(final String declared) {
        assertThatThrownBy(() -> PluginApiCompatibility.check("fmt", String.class, declared, "1.3.2"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("declares plugin API version " + declared);
    }

    @Test
    @DisplayName("a null version refuses start up and the venue's own version is the artifact's")
    void aNullVersionRefusesStartUpAndTheVenuesOwnVersionIsTheArtifacts() {
        assertThatThrownBy(() -> PluginApiCompatibility.check("fmt", String.class, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("this venue's " + PluginApiVersion.CURRENT);
        assertThatCode(() -> PluginApiCompatibility.check("fmt", String.class, PluginApiVersion.BASELINE))
                .doesNotThrowAnyException();
        assertThatCode(() -> PluginApiCompatibility.check("fmt", String.class, PluginApiVersion.CURRENT))
                .doesNotThrowAnyException();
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
