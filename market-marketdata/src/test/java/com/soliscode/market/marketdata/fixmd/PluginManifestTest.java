/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd;

import java.util.Optional;

import org.junit.jupiter.api.Test;

import com.soliscode.market.api.fixmd.spi.PluginManifest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

final class PluginManifestTest {

    @Test
    void rejectsBlankFormatId() {
        assertThatThrownBy(() -> new PluginManifest(
                "", 1, "FIX.4.4", Optional.empty(), Optional.empty(), 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsZeroSchemaVersion() {
        assertThatThrownBy(() -> new PluginManifest(
                "fix.4.4.standard", 0, "FIX.4.4", Optional.empty(), Optional.empty(), 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void preservesAllAccessors() {
        final PluginManifest mf = new PluginManifest(
                "fix.4.4.standard", 1, "FIX.4.4",
                Optional.of("fix.4.2.standard"), Optional.of("9"), 4096);
        assertThat(mf.formatId()).isEqualTo("fix.4.4.standard");
        assertThat(mf.schemaVersion()).isEqualTo(1);
        assertThat(mf.beginString()).isEqualTo("FIX.4.4");
        assertThat(mf.extendsBase()).contains("fix.4.2.standard");
        assertThat(mf.applVerId()).contains("9");
        assertThat(mf.maxBodyBytes()).isEqualTo(4096);
    }
}
