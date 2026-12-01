/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

/// Creates the application `DataSource`, runs Flyway schema migrations, and
/// exposes a `JdbcTemplate` for the persistence layer.
///
/// Active only when `market.config.source=JDBC` or
/// `market.persistence.enabled=true`.
@Configuration
@ConditionalOnProperty(name = "market.config.source", havingValue = "JDBC")
public class DatabaseConfiguration {

    /// Creates database configuration.
    public DatabaseConfiguration() {}

    /// Creates the HikariCP connection pool data source, its schema migrated (scripts in
    /// `classpath:db/migration`). T-0182: several beans read the database when they are created, and
    /// nothing orders them after a migration of its own, so none can be given the pool before it.
    ///
    /// @param configSource config-source properties
    /// @return pooled data source
    @Bean(destroyMethod = "close")
    public DataSource dataSource(final ConfigSourceProperties configSource) {
        HikariConfig cfg = new HikariConfig();
        if (configSource.datasource() != null) {
            ConfigSourceProperties.DatasourceConfig ds = configSource.datasource();
            cfg.setJdbcUrl(ds.url());
            cfg.setUsername(ds.username());
            cfg.setPassword(ds.password());
        }
        cfg.setPoolName("market-pool");
        cfg.setMaximumPoolSize(10);
        cfg.setMinimumIdle(2);
        cfg.setConnectionTimeout(30_000);
        cfg.setIdleTimeout(600_000);
        cfg.setMaxLifetime(1_800_000);
        HikariDataSource pool = new HikariDataSource(cfg);
        try {
            migrations(pool).migrate();
        } catch (final RuntimeException e) {
            pool.close();
            throw e;
        }
        return pool;
    }

    /// The migrations of the configured DataSource, which [#dataSource] has applied.
    ///
    /// @param dataSource application data source
    /// @return configured Flyway instance
    @Bean
    public Flyway flyway(final DataSource dataSource) {
        return migrations(dataSource);
    }

    private static Flyway migrations(final DataSource dataSource) {
        return Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .baselineOnMigrate(true)
                .load();
    }

    /// Creates a JdbcTemplate for the persistence layer.
    ///
    /// @param dataSource application data source
    /// @return JDBC template
    @Bean
    public JdbcTemplate jdbcTemplate(final DataSource dataSource) {
        return new JdbcTemplate(dataSource);
    }
}
