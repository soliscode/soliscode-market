/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;

import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.zaxxer.hikari.HikariDataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0182: whatever is given the venue's `DataSource` finds its schema migrated.
@Tag("unit")
class DatabaseConfigurationTest {

    private final DatabaseConfiguration configuration = new DatabaseConfiguration();

    @Test
    @DisplayName("an empty database has its tables when the DataSource is returned, with no other bean created")
    void theDataSourceIsMigrated() throws Exception {
        try (HikariDataSource pool = (HikariDataSource) configuration.dataSource(database());
             Connection connection = pool.getConnection();
             Statement statement = connection.createStatement();
             ResultSet firms = statement.executeQuery("SELECT COUNT(*) FROM market_firms")) {
            assertThat(firms.next()).isTrue();
            assertThat(configuration.flyway(pool).info().pending()).isEmpty();
        }
    }

    @Test
    @DisplayName("a database that cannot be migrated gives no DataSource")
    void aDatabaseThatCannotBeMigratedGivesNone() throws Exception {
        ConfigSourceProperties database = database();
        try (HikariDataSource pool = (HikariDataSource) configuration.dataSource(database);
             Connection connection = pool.getConnection();
             Statement statement = connection.createStatement()) {
            statement.executeUpdate("UPDATE \"flyway_schema_history\" SET \"checksum\" = 1 WHERE \"version\" = '1'");
            assertThatThrownBy(() -> configuration.dataSource(database)).isInstanceOf(FlywayException.class);
        }
    }

    private static ConfigSourceProperties database() {
        return new ConfigSourceProperties(ConfigSourceProperties.Source.JDBC,
                new ConfigSourceProperties.DatasourceConfig("jdbc:h2:mem:database-configuration-" + System.nanoTime()
                        + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;NON_KEYWORDS=KEY,VALUE",
                        "sa", ""));
    }
}
