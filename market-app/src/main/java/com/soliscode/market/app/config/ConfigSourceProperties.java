/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;

/// `market.config.*` configuration-source settings (T-0145 — formerly the
/// `MarketProperties.ConfigSource` nested record).
///
/// @param source source type (YAML or JDBC)
/// @param datasource JDBC datasource settings
@ConfigurationProperties(prefix = "market.config")
public record ConfigSourceProperties(
        Source source,
        DatasourceConfig datasource
) {
    /// Configuration source type.
    public enum Source {
        /// YAML file source.
        YAML,
        /// JDBC database source.
        JDBC
    }

    /// JDBC datasource connection settings.
    ///
    /// @param url JDBC URL
    /// @param username database username
    /// @param password database password
    public record DatasourceConfig(
            @Nullable String url,
            @Nullable String username,
            @Nullable String password
    ) {}
}
