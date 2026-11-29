/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.plugin;

import java.nio.file.Path;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;

/// Where the venue finds plugins besides its class path (T-0413, ADR 051 §3), bound from
/// `market.plugins.*`:
///
/// ```yaml
/// market:
///   plugins:
///     directory: /opt/venue/plugins   # unset by default: the class path only
/// ```
///
/// The directory is a string, read as a file-system path (relative to the working directory),
/// never as a class-path resource.
///
/// @param directory directory of plugin jars, each `*.jar` in it put on one class loader at start-up
@ConfigurationProperties(prefix = "market.plugins")
public record PluginsProperties(@Nullable String directory) {

    /// Returns the directory as a path.
    ///
    /// @return the directory, or `null` when unset or blank (the class path only)
    public @Nullable Path directoryPath() {
        return directory == null || directory.isBlank() ? null : Path.of(directory);
    }
}
