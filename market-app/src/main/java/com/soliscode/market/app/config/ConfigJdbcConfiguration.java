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
import com.soliscode.market.api.InstrumentGroupService;
import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.SystemConfigService;
import com.soliscode.market.app.instrument.InstrumentGroupJdbcDualWriter;
import com.soliscode.market.app.instrument.InstrumentJdbcStore;
import com.soliscode.market.app.membership.MembershipJdbcDualWriter;
import com.soliscode.market.transport.admin.AdminBroadcastChannel;

import tools.jackson.databind.ObjectMapper;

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

    /// Feature 031 Phase 3b.2-deferred — dual-writes firm + account
    /// mutations into `market_firms` / `market_accounts`. Same lifecycle
    /// semantics as the config dual-writer (REPLAY events filtered out;
    /// log-first durability).
    ///
    /// @param dataSource the JDBC `DataSource`
    /// @return the membership dual-writer
    @Bean(destroyMethod = "close")
    public MembershipJdbcDualWriter membershipJdbcDualWriter(final DataSource dataSource) {
        return new MembershipJdbcDualWriter(dataSource);
    }

    /// Registers the membership dual-writer as a listener on the
    /// membership service once the context is fully initialized.
    ///
    /// @param membershipDualWriter the dual-writer
    /// @param membershipService    the membership service
    /// @return the listener
    @Bean
    public ApplicationListener<ApplicationReadyEvent> membershipJdbcDualWriterRegistrar(
            final MembershipJdbcDualWriter membershipDualWriter, final MembershipService membershipService) {
        return event -> membershipDualWriter.register(membershipService);
    }

    /// Feature 033 Phase E — dual-writes instrument-group mutations into
    /// `market_instrument_groups`. Same lifecycle semantics as the config
    /// and membership dual-writers (REPLAY events filtered out; log-first
    /// durability).
    ///
    /// @param dataSource the JDBC `DataSource`
    /// @return the instrument-group dual-writer
    @Bean(destroyMethod = "close")
    public InstrumentGroupJdbcDualWriter instrumentGroupJdbcDualWriter(final DataSource dataSource) {
        return new InstrumentGroupJdbcDualWriter(dataSource);
    }

    /// Registers the instrument-group dual-writer as a listener on the
    /// group service once the context is fully initialized.
    ///
    /// @param instrumentGroupDualWriter the dual-writer
    /// @param instrumentGroupService    the group service
    /// @return the listener
    @Bean
    public ApplicationListener<ApplicationReadyEvent> instrumentGroupJdbcDualWriterRegistrar(
            final InstrumentGroupJdbcDualWriter instrumentGroupDualWriter,
            final InstrumentGroupService instrumentGroupService) {
        return event -> instrumentGroupDualWriter.register(instrumentGroupService);
    }

    /// Feature 041 RD-8 (T-0294): the instrument store. `InstrumentBootstrap` loads it after the
    /// settings seed the instruments; the listener below writes later changes through.
    ///
    /// @param dataSource the JDBC `DataSource`
    /// @param mapper     the JSON mapper
    /// @return the store
    @Bean(destroyMethod = "close")
    public InstrumentJdbcStore instrumentJdbcStore(final DataSource dataSource, final ObjectMapper mapper) {
        return new InstrumentJdbcStore(dataSource, mapper);
    }

    /// Registers the instrument store on the instrument service once the context is ready.
    ///
    /// @param store             the store
    /// @param instrumentService the instrument service
    /// @return the listener
    @Bean
    public ApplicationListener<ApplicationReadyEvent> instrumentJdbcStoreRegistrar(
            final InstrumentJdbcStore store, final InstrumentService instrumentService) {
        return event -> store.register(instrumentService);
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
