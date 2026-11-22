/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.info.Info;

import com.soliscode.market.api.fixmd.spi.PluginManifest;
import com.soliscode.market.marketdata.fixmd.MdFixPluginRegistry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

final class MdFixPluginsInfoContributorTest {

    @Test
    void emitsOneEntryPerLoadedPlugin() {
        final MdFixPluginRegistry registry = mock(MdFixPluginRegistry.class);
        final PluginManifest fix44 = new PluginManifest(
                "fix.4.4.standard", 1, "FIX.4.4", Optional.empty(), Optional.empty(), 0);
        final PluginManifest overlay = new PluginManifest(
                "fix.4.4.cme.overlay", 1, "FIX.4.4",
                Optional.of("fix.4.4.standard"), Optional.empty(), 0);
        when(registry.loadedManifests()).thenReturn(List.of(fix44, overlay));
        when(registry.loadDurationNanos("fix.4.4.standard")).thenReturn(123_456_789L);
        when(registry.loadDurationNanos("fix.4.4.cme.overlay")).thenReturn(987_654_321L);

        final Info.Builder builder = new Info.Builder();
        new MdFixPluginsInfoContributor(registry).contribute(builder);

        @SuppressWarnings("unchecked")
        final Map<String, Object> mdFix = (Map<String, Object>) builder.build().getDetails().get("md.fix");
        @SuppressWarnings("unchecked")
        final List<Map<String, Object>> plugins = (List<Map<String, Object>>) mdFix.get("plugins");

        assertThat(plugins).hasSize(2);
        assertThat(plugins.get(0)).containsEntry("formatId", "fix.4.4.standard");
        assertThat(plugins.get(0)).containsEntry("schemaVersion", 1);
        assertThat(plugins.get(0)).containsEntry("beginString", "FIX.4.4");
        assertThat(plugins.get(0)).doesNotContainKey("extendsBase");
        assertThat(plugins.get(0)).containsEntry("loadDurationMs", 123L);

        assertThat(plugins.get(1)).containsEntry("formatId", "fix.4.4.cme.overlay");
        assertThat(plugins.get(1)).containsEntry("extendsBase", "fix.4.4.standard");
        assertThat(plugins.get(1)).containsEntry("loadDurationMs", 987L);
    }
}
