/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

import org.springframework.boot.actuate.info.Info;
import org.springframework.boot.actuate.info.InfoContributor;

import com.soliscode.market.marketdata.spi.MdSbeChannelBinding;
import com.soliscode.market.marketdata.spi.MdSbeFormatPlugin;
import com.soliscode.market.marketdata.spi.MdSbePluginRegistry;

/// Actuator `InfoContributor` adding an `md.sbe.plugins` array under
/// `GET /actuator/info` — one entry per loaded plugin with
/// `(formatId, schemaVersion, channels, loadDurationMs)`.
///
/// Mirrors F-038's [`MdFixPluginsInfoContributor`][MdFixPluginsInfoContributor]
/// so operators see one consistent shape across both wire-format subsystems.
/// Satisfies the F-037 OBS-3 / OBS-4 equivalents (per-plugin discoverability
/// and load-duration surfacing) and subsumes the scope of T-0105.
public final class MdSbePluginsInfoContributor implements InfoContributor {

    private final MdSbePluginRegistry registry;

    /// Creates the contributor.
    ///
    /// @param registryArg the SBE plugin registry to expose
    public MdSbePluginsInfoContributor(final MdSbePluginRegistry registryArg) {
        this.registry = Objects.requireNonNull(registryArg, "registry");
    }

    @Override
    public void contribute(final Info.Builder builder) {
        final List<Map<String, Object>> entries = new ArrayList<>();
        for (final MdSbeFormatPlugin plugin : registry.formatPlugins()) {
            final Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("formatId", plugin.formatId());
            entry.put("schemaVersion", plugin.schemaVersion());
            entry.put("channels", channelDescriptors(plugin.channels()));
            entry.put("loadDurationMs", TimeUnit.NANOSECONDS.toMillis(
                    registry.loadDurationNanos(plugin.formatId())));
            entries.add(entry);
        }
        final Map<String, Object> mdSbe = new LinkedHashMap<>();
        mdSbe.put("plugins", entries);
        builder.withDetail("md.sbe", mdSbe);
    }

    private static List<Map<String, Object>> channelDescriptors(
            final List<MdSbeChannelBinding> channels) {
        final List<Map<String, Object>> result = new ArrayList<>(channels.size());
        for (final MdSbeChannelBinding c : channels) {
            final Map<String, Object> d = new LinkedHashMap<>();
            d.put("name", c.channelName());
            d.put("transport", c.kind().name());
            result.add(d);
        }
        return result;
    }
}
