/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.instrument;

import javax.sql.DataSource;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.soliscode.market.api.InstrumentGroupService;
import com.soliscode.market.api.InstrumentService;

import tools.jackson.databind.ObjectMapper;

/// Features 033 and 041 — JDBC-source wiring for instruments and instrument groups, active when
/// `market.config.source=JDBC` (formerly in `ConfigJdbcConfiguration`; T-0423 moved it here so
/// that the `config` package does not depend on this one).
@Configuration
@ConditionalOnProperty(name = "market.config.source", havingValue = "JDBC")
public class InstrumentJdbcConfiguration {

    /// Creates the instrument JDBC configuration.
    public InstrumentJdbcConfiguration() {}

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
}
