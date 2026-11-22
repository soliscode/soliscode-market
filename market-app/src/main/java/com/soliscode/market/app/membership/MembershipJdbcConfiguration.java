/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.membership;

import javax.sql.DataSource;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.soliscode.market.api.MembershipService;

/// Feature 031 Phase 3b.2-deferred — JDBC-source wiring for membership, active when
/// `market.config.source=JDBC` (formerly in `ConfigJdbcConfiguration`; T-0423 moved it here so
/// that the `config` package does not depend on this one).
@Configuration
@ConditionalOnProperty(name = "market.config.source", havingValue = "JDBC")
public class MembershipJdbcConfiguration {

    /// Creates the membership JDBC configuration.
    public MembershipJdbcConfiguration() {}

    /// Dual-writes firm + account mutations into `market_firms` / `market_accounts`. Same
    /// lifecycle semantics as the config dual-writer (REPLAY events filtered out; log-first
    /// durability).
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
}
