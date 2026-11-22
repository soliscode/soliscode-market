/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.info.Info;

import com.soliscode.market.marketdata.spi.MdSbeChannelBinding;
import com.soliscode.market.marketdata.spi.MdSbeFormatPlugin;
import com.soliscode.market.marketdata.spi.MdSbePluginRegistry;
import com.soliscode.market.marketdata.spi.MdSbeTransportKind;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

final class MdSbePluginsInfoContributorTest {

    @Test
    void emitsOneEntryPerLoadedPluginWithChannelsAndDuration() {
        final MdSbeFormatPlugin plugin = mock(MdSbeFormatPlugin.class);
        final MdSbeChannelBinding live = mock(MdSbeChannelBinding.class);
        final MdSbeChannelBinding snap = mock(MdSbeChannelBinding.class);
        when(live.channelName()).thenReturn("live");
        when(live.kind()).thenReturn(MdSbeTransportKind.AERON_MULTICAST);
        when(snap.channelName()).thenReturn("snapshot");
        when(snap.kind()).thenReturn(MdSbeTransportKind.AERON_MULTICAST);
        when(plugin.formatId()).thenReturn("venue.default.v1");
        when(plugin.schemaVersion()).thenReturn(1);
        when(plugin.channels()).thenReturn(List.of(live, snap));

        final MdSbePluginRegistry registry = mock(MdSbePluginRegistry.class);
        when(registry.formatPlugins()).thenReturn(List.of(plugin));
        when(registry.loadDurationNanos("venue.default.v1")).thenReturn(7_500_000L);

        final Info.Builder builder = new Info.Builder();
        new MdSbePluginsInfoContributor(registry).contribute(builder);

        @SuppressWarnings("unchecked")
        final Map<String, Object> mdSbe = (Map<String, Object>) builder.build().getDetails().get("md.sbe");
        @SuppressWarnings("unchecked")
        final List<Map<String, Object>> plugins = (List<Map<String, Object>>) mdSbe.get("plugins");

        assertThat(plugins).hasSize(1);
        final Map<String, Object> entry = plugins.get(0);
        assertThat(entry).containsEntry("formatId", "venue.default.v1");
        assertThat(entry).containsEntry("schemaVersion", 1);
        assertThat(entry).containsEntry("loadDurationMs", 7L);

        @SuppressWarnings("unchecked")
        final List<Map<String, Object>> channels =
                (List<Map<String, Object>>) entry.get("channels");
        assertThat(channels).hasSize(2);
        assertThat(channels.get(0)).containsEntry("name", "live");
        assertThat(channels.get(0)).containsEntry("transport", "AERON_MULTICAST");
        assertThat(channels.get(1)).containsEntry("name", "snapshot");
    }

    @Test
    void emitsEmptyPluginsArrayWhenRegistryHasNoPlugins() {
        final MdSbePluginRegistry registry = mock(MdSbePluginRegistry.class);
        when(registry.formatPlugins()).thenReturn(List.of());

        final Info.Builder builder = new Info.Builder();
        new MdSbePluginsInfoContributor(registry).contribute(builder);

        @SuppressWarnings("unchecked")
        final Map<String, Object> mdSbe = (Map<String, Object>) builder.build().getDetails().get("md.sbe");
        @SuppressWarnings("unchecked")
        final List<Map<String, Object>> plugins = (List<Map<String, Object>>) mdSbe.get("plugins");
        assertThat(plugins).isEmpty();
    }
}
