/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.adminui;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.io.TempDir;

import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.test.datasource.AbstractDataSourcePluginTck;

/// The WebUI SPI conformance kit (`webui-datasource-tck`) run against the venue plugin.
///
/// It runs over the `feed-status` table, which the plugin refreshes on every status interval
/// whether or not the venue's queues exist, so the kit sees a continuous record stream from a real
/// plugin with its real feed runtime. The venue directories are left absent, so the kit also runs
/// with the core waiting for the venue (and never creating its directories, ADR-037 rule I-2).
class VenueDataSourcePluginTckTest extends AbstractDataSourcePluginTck {

    @TempDir
    static Path venue;

    @Override
    protected DataSourcePlugin createPlugin() {
        return new VenueDataSourcePlugin();
    }

    @Override
    protected Map<String, String> config() {
        return Map.of(
                "commandLogDir", venue.resolve("commands").toString(),
                "eventLogDir", venue.resolve("events").toString(),
                "adminBroadcastDir", venue.resolve("admin-broadcast").toString(),
                "statusIntervalMs", "10");
    }

    @Override
    protected TableSpec table() {
        return TableSpec.of("feed-status", List.of("feed"));
    }

    @Override
    protected boolean providesSnapshot() {
        return true;
    }
}
