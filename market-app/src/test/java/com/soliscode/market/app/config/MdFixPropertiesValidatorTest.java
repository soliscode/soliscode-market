/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.soliscode.market.api.fixmd.spi.PluginManifest;
import com.soliscode.market.marketdata.fixmd.MdFixPluginRegistry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

final class MdFixPropertiesValidatorTest {

    private static final PluginManifest FIX44 = new PluginManifest(
            "fix.4.4.standard", 1, "FIX.4.4", Optional.empty(), Optional.empty(), 0);

    @Test
    void allChecksPassWithLoadedReferences() {
        final MdFixPluginRegistry registry = mock(MdFixPluginRegistry.class);
        when(registry.knownFormatIds()).thenReturn(Set.of("fix.4.4.standard"));
        when(registry.loadedManifests()).thenReturn(java.util.List.of(FIX44));

        final MdFixProperties props = new MdFixProperties(
                true,
                MdFixProperties.PluginDegraded.defaults(),
                MdFixProperties.FrameQueue.defaults(),
                MdFixProperties.AdminPipeline.defaults(),
                Map.of(),
                Map.of("CLIENT-A", "fix.4.4.standard"),
                "");

        new MdFixPropertiesValidator(props, registry).validate();
    }

    @Test
    void dia3RejectsDialectReferencingUnloadedFormatId() {
        final MdFixPluginRegistry registry = mock(MdFixPluginRegistry.class);
        when(registry.knownFormatIds()).thenReturn(Set.of("fix.4.4.standard"));
        when(registry.loadedManifests()).thenReturn(java.util.List.of(FIX44));

        final MdFixProperties props = new MdFixProperties(
                true,
                MdFixProperties.PluginDegraded.defaults(),
                MdFixProperties.FrameQueue.defaults(),
                MdFixProperties.AdminPipeline.defaults(),
                Map.of(),
                Map.of("CLIENT-A", "fix.5.0.unknown"),
                "");

        assertThatThrownBy(() -> new MdFixPropertiesValidator(props, registry).validate())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("DIA-3")
                .hasMessageContaining("CLIENT-A")
                .hasMessageContaining("fix.5.0.unknown");
    }

    @Test
    void ext2RejectsOverlayMissingBase() {
        final PluginManifest overlay = new PluginManifest(
                "fix.4.4.overlay", 1, "FIX.4.4",
                Optional.of("missing.base"), Optional.empty(), 0);
        final MdFixPluginRegistry registry = mock(MdFixPluginRegistry.class);
        when(registry.knownFormatIds()).thenReturn(Set.of("fix.4.4.standard", "fix.4.4.overlay"));
        when(registry.loadedManifests()).thenReturn(java.util.List.of(FIX44, overlay));

        final MdFixProperties props = propsWithDialect(Map.of());

        assertThatThrownBy(() -> new MdFixPropertiesValidator(props, registry).validate())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("EXT-2")
                .hasMessageContaining("missing.base");
    }

    @Test
    void defaultDialectRejectedWhenReferencedPluginNotLoaded() {
        final MdFixPluginRegistry registry = mock(MdFixPluginRegistry.class);
        when(registry.knownFormatIds()).thenReturn(Set.of("fix.4.2.standard"));
        when(registry.loadedManifests()).thenReturn(java.util.List.of(
                new PluginManifest("fix.4.2.standard", 1, "FIX.4.2",
                        Optional.empty(), Optional.empty(), 0)));

        final MdFixProperties props = new MdFixProperties(
                true,
                MdFixProperties.PluginDegraded.defaults(),
                MdFixProperties.FrameQueue.defaults(),
                MdFixProperties.AdminPipeline.defaults(),
                Map.of(),
                Map.of(),
                "fix.4.4.standard");

        assertThatThrownBy(() -> new MdFixPropertiesValidator(props, registry).validate())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("default-dialect")
                .hasMessageContaining("fix.4.4.standard");
    }

    @Test
    void defaultDialectEmptySkipsValidation() {
        final MdFixPluginRegistry registry = mock(MdFixPluginRegistry.class);
        when(registry.knownFormatIds()).thenReturn(Set.of("fix.4.2.standard"));
        when(registry.loadedManifests()).thenReturn(java.util.List.of(
                new PluginManifest("fix.4.2.standard", 1, "FIX.4.2",
                        Optional.empty(), Optional.empty(), 0)));

        final MdFixProperties props = new MdFixProperties(
                true,
                MdFixProperties.PluginDegraded.defaults(),
                MdFixProperties.FrameQueue.defaults(),
                MdFixProperties.AdminPipeline.defaults(),
                Map.of(),
                Map.of(),
                "");

        new MdFixPropertiesValidator(props, registry).validate();
    }

    @Test
    void aggregatesMultipleViolationsIntoOneMessage() {
        final MdFixPluginRegistry registry = mock(MdFixPluginRegistry.class);
        when(registry.knownFormatIds()).thenReturn(Set.of("fix.4.2.standard"));
        when(registry.loadedManifests()).thenReturn(java.util.List.of(
                new PluginManifest("fix.4.2.standard", 1, "FIX.4.2",
                        Optional.empty(), Optional.empty(), 0)));

        final MdFixProperties props = new MdFixProperties(
                true,
                MdFixProperties.PluginDegraded.defaults(),
                MdFixProperties.FrameQueue.defaults(),
                MdFixProperties.AdminPipeline.defaults(),
                Map.of(),
                Map.of("CLIENT-A", "fix.5.0.unknown"),
                "fix.4.4.standard");

        assertThatThrownBy(() -> new MdFixPropertiesValidator(props, registry).validate())
                .isInstanceOf(IllegalStateException.class)
                .satisfies(ex -> {
                    assertThat(ex.getMessage()).contains("DIA-3");
                    assertThat(ex.getMessage()).contains("default-dialect");
                });
    }

    private static MdFixProperties propsWithDialect(final Map<String, String> dialects) {
        return new MdFixProperties(
                true,
                MdFixProperties.PluginDegraded.defaults(),
                MdFixProperties.FrameQueue.defaults(),
                MdFixProperties.AdminPipeline.defaults(),
                Map.of(),
                dialects,
                "");
    }
}
