package com.soliscode.market.api.fixmd.spi;

import java.util.Optional;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Tag("unit")
class PluginManifestTest {

    @Test
    void compactCtor_rejectsBlankFormatId() {
        assertThatThrownBy(() -> new PluginManifest(
                " ", 1, "FIX.4.4", Optional.empty(), Optional.empty(), 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("formatId");
    }

    @Test
    void compactCtor_rejectsNonPositiveSchemaVersion() {
        assertThatThrownBy(() -> new PluginManifest(
                "fix.4.4", 0, "FIX.4.4", Optional.empty(), Optional.empty(), 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("schemaVersion must be positive");
    }

    @Test
    void compactCtor_rejectsBlankBeginString() {
        assertThatThrownBy(() -> new PluginManifest(
                "fix.4.4", 1, "  ", Optional.empty(), Optional.empty(), 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("beginString");
    }

    @Test
    void compactCtor_rejectsNullExtendsBase() {
        assertThatThrownBy(() -> new PluginManifest(
                "fix.4.4", 1, "FIX.4.4", null, Optional.empty(), 0))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("extendsBase");
    }

    @Test
    void compactCtor_rejectsNullApplVerId() {
        assertThatThrownBy(() -> new PluginManifest(
                "fix.4.4", 1, "FIX.4.4", Optional.empty(), null, 0))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("applVerId");
    }

    @Test
    void validManifest_succeeds() {
        PluginManifest m = new PluginManifest(
                "fix.4.4.standard", 1, "FIX.4.4",
                Optional.of("fix.4.4.base"), Optional.empty(), 8192);
        assertThat(m.formatId()).isEqualTo("fix.4.4.standard");
        assertThat(m.schemaVersion()).isEqualTo(1);
        assertThat(m.extendsBase()).contains("fix.4.4.base");
        assertThat(m.maxBodyBytes()).isEqualTo(8192);
    }
}
