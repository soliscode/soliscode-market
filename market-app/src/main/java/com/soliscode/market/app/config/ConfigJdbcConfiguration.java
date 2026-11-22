/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.soliscode.market.api.ConfigKeyCatalog;
import com.soliscode.market.api.SystemConfigService;
import com.soliscode.market.transport.admin.AdminBroadcastChannel;

/// Feature 031 Phase 3 — JDBC-source wiring for the config subsystem.
///
/// Active only on the PRIMARY process when `market.config.source=JDBC`:
/// - `ConfigJdbcDualWriter` registers as a listener on every typed key
///   and write-throughs to `market_config_properties`.
/// - `ConfigAuditProjector` tails a dedicated reader on the admin
///   broadcast log and INSERTs into `market_config_audit`.
///
/// Topology A with `market.config.source=JDBC` is supported too —
/// the broadcast channel may be absent, in which case only the
/// dual-writer is active (no audit projector since there's nothing to
/// tail).
///
/// The membership, instrument and instrument-group stores' JDBC wiring is in
/// `membership.MembershipJdbcConfiguration` and `instrument.InstrumentJdbcConfiguration`.
@Configuration
@ConditionalOnProperty(name = "market.config.source", havingValue = "JDBC")
public class ConfigJdbcConfiguration {

    /// Creates the JDBC configuration.
    public ConfigJdbcConfiguration() {}

    /// The dual-writer bean. Registered post-init by the
    /// `ApplicationReadyEvent` listener below so the catalog is fully
    /// populated before we iterate it.
    ///
    /// @param dataSource the JDBC DataSource
    /// @return the dual-writer
    @Bean(destroyMethod = "close")
    public ConfigJdbcDualWriter configJdbcDualWriter(final DataSource dataSource) {
        return new ConfigJdbcDualWriter(dataSource);
    }

    /// Registers the dual-writer as a listener on every typed key once
    /// the context is fully initialized (so the catalog has all
    /// registrars contributed to it).
    ///
    /// T-0296: a listener bean taking its collaborators as arguments. An `@EventListener` method
    /// may take only the event; with more parameters Spring refused the configuration and a venue
    /// on the JDBC source did not start.
    ///
    /// @param dualWriter   the dual-writer
    /// @param service      the system config service
    /// @param catalog      the catalog
    /// @return the listener
    @Bean
    public ApplicationListener<ApplicationReadyEvent> configJdbcDualWriterRegistrar(
            final ConfigJdbcDualWriter dualWriter, final SystemConfigService service,
            final ConfigKeyCatalog catalog) {
        return event -> dualWriter.register(service, catalog);
    }

    /// The audit projector bean. Created only when an
    /// `AdminBroadcastChannel` is present (Topology B/C primary + JDBC);
    /// opens its own Chronicle tailer starting from the beginning so the
    /// projector can be restarted without skipping events.
    ///
    /// @param logPath the Chronicle Queue directory path
    /// @param dataSource the JDBC DataSource
    /// @return the projector
    @Bean(initMethod = "start", destroyMethod = "stop")
    @ConditionalOnExpression(
            "'${market.admin.broadcast.mode:}'.equals('PRIMARY')")
    public ConfigAuditProjector configAuditProjector(
            final @Value("${market.admin.broadcast.log-path}") String logPath,
            final DataSource dataSource) {
        AdminBroadcastChannel auditTailer = new AdminBroadcastChannel(
                logPath, /*tailFromStart=*/true);
        return new ConfigAuditProjector(
                auditTailer, dataSource, "config-audit-projector", 100_000L);
    }
}
