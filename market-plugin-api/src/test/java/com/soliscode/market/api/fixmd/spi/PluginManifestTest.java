/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixmd.spi;

import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Tag("unit")
class PluginManifestTest {

    @Test
    @DisplayName("compact ctor rejects blank format id")
    void compactCtorRejectsBlankFormatId() {
        assertThatThrownBy(() -> new PluginManifest(
                " ", 1, "FIX.4.4", Optional.empty(), Optional.empty(), 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("formatId");
    }

    @Test
    @DisplayName("compact ctor rejects non positive schema version")
    void compactCtorRejectsNonPositiveSchemaVersion() {
        assertThatThrownBy(() -> new PluginManifest(
                "fix.4.4", 0, "FIX.4.4", Optional.empty(), Optional.empty(), 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("schemaVersion must be positive");
    }

    @Test
    @DisplayName("compact ctor rejects blank begin string")
    void compactCtorRejectsBlankBeginString() {
        assertThatThrownBy(() -> new PluginManifest(
                "fix.4.4", 1, "  ", Optional.empty(), Optional.empty(), 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("beginString");
    }

    @Test
    @DisplayName("compact ctor rejects null extends base")
    void compactCtorRejectsNullExtendsBase() {
        assertThatThrownBy(() -> new PluginManifest(
                "fix.4.4", 1, "FIX.4.4", null, Optional.empty(), 0))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("extendsBase");
    }

    @Test
    @DisplayName("compact ctor rejects null appl ver id")
    void compactCtorRejectsNullApplVerId() {
        assertThatThrownBy(() -> new PluginManifest(
                "fix.4.4", 1, "FIX.4.4", Optional.empty(), null, 0))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("applVerId");
    }

    @Test
    @DisplayName("valid manifest succeeds")
    void validManifestSucceeds() {
        PluginManifest m = new PluginManifest(
                "fix.4.4.standard", 1, "FIX.4.4",
                Optional.of("fix.4.4.base"), Optional.empty(), 8192);
        assertThat(m.formatId()).isEqualTo("fix.4.4.standard");
        assertThat(m.schemaVersion()).isEqualTo(1);
        assertThat(m.extendsBase()).contains("fix.4.4.base");
        assertThat(m.maxBodyBytes()).isEqualTo(8192);
    }
}
