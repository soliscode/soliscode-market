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

import com.soliscode.market.api.fixmd.spi.PluginManifest;
import com.soliscode.market.marketdata.fixmd.MdFixPluginRegistry;

/// Actuator `InfoContributor` that adds an `md.fix.plugins` array to
/// `GET /actuator/info` — one entry per loaded plugin with
/// `(formatId, schemaVersion, beginString, extendsBase, applVerId, loadDurationMs)`.
///
/// Satisfies Rule OBS-3 / OBS-4 (per-plugin discoverability and load-duration
/// surfacing).
public final class MdFixPluginsInfoContributor implements InfoContributor {

    private final MdFixPluginRegistry registry;

    /// Creates the contributor.
    ///
    /// @param registryArg the FIX plugin registry to expose
    public MdFixPluginsInfoContributor(final MdFixPluginRegistry registryArg) {
        this.registry = Objects.requireNonNull(registryArg, "registry");
    }

    @Override
    public void contribute(final Info.Builder builder) {
        final List<Map<String, Object>> entries = new ArrayList<>();
        for (final PluginManifest mf : registry.loadedManifests()) {
            final Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("formatId", mf.formatId());
            entry.put("schemaVersion", mf.schemaVersion());
            entry.put("beginString", mf.beginString());
            mf.extendsBase().ifPresent(b -> entry.put("extendsBase", b));
            mf.applVerId().ifPresent(a -> entry.put("applVerId", a));
            entry.put("loadDurationMs", TimeUnit.NANOSECONDS.toMillis(
                    registry.loadDurationNanos(mf.formatId())));
            entries.add(entry);
        }
        final Map<String, Object> mdFix = new LinkedHashMap<>();
        mdFix.put("plugins", entries);
        builder.withDetail("md.fix", mdFix);
    }
}
