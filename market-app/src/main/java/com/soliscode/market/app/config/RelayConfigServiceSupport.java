/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.List;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;

import com.soliscode.market.api.ConfigKeyCatalog;
import com.soliscode.market.api.ConfigKeyRegistrar;
import com.soliscode.market.api.SystemConfigService;
import com.soliscode.market.refdata.InMemorySystemConfigService;
import com.soliscode.market.session.RiskKeysRegistrar;

/// Minimal `ConfigKeyCatalog` + `InMemorySystemConfigService` wiring for
/// non-primary Spring contexts (Topology B/C relay, standby). Imports
/// only the beans required by `ConfigBroadcastConfiguration.TAILER` mode
/// — no risk config, no participant registry, no matching-engine beans.
///
/// Every bean is guarded by `@ConditionalOnMissingBean` so the primary
/// context (which component-scans `com.soliscode.market.app.config` and
/// discovers this class alongside `RiskBeansConfiguration`) does not
/// register duplicates — `RiskBeansConfiguration`'s beans win and these
/// ones skip.
///
/// The bean methods are deliberately named `relay*` so they don't
/// collide by-name with `RiskBeansConfiguration`'s factory methods in
/// contexts where component scan picks up both.
///
/// Feature 031 Phase 2.
@Configuration
@Profile({"topology-b-relay", "topology-b-ha-relay", "topology-b-marketdata-standby",
        "topology-c-relay"})
public class RelayConfigServiceSupport {

    /// Creates the relay-side config service support.
    public RelayConfigServiceSupport() {}

    /// Registers `RiskKeys` with the catalog (same as primary — keeps
    /// the catalog shape consistent across processes).
    ///
    /// @return the risk-keys registrar
    @Bean
    @ConditionalOnMissingBean(ConfigKeyRegistrar.class)
    public ConfigKeyRegistrar relayRiskKeysRegistrar() {
        return new RiskKeysRegistrar();
    }

    /// Aggregates every `ConfigKeyRegistrar` bean discovered in this
    /// context into an immutable catalog.
    ///
    /// @param registrars all registrars
    /// @return the catalog
    @Bean
    @ConditionalOnMissingBean(ConfigKeyCatalog.class)
    public ConfigKeyCatalog relayConfigKeyCatalog(final List<ConfigKeyRegistrar> registrars) {
        return new ConfigKeyCatalogImpl(registrars);
    }

    /// The local overlay driven by the `ConfigBroadcastTailer`. No legacy
    /// `ConfigProvider` bridge on the relay side — consumers migrating to
    /// the typed API in later phases use this overlay directly.
    ///
    /// @param catalog the catalog
    /// @return the in-memory overlay
    @Bean
    @ConditionalOnMissingBean(InMemorySystemConfigService.class)
    public InMemorySystemConfigService relayInMemorySystemConfigService(
            final ConfigKeyCatalog catalog) {
        return new InMemorySystemConfigService(null, catalog);
    }

    /// Default `SystemConfigService` for processes that don't run the
    /// primary-side `CommandLogSystemConfigService`. On relay/standby,
    /// reads resolve through the overlay; writes are not supported (the
    /// broadcast channel is read-only on this side).
    ///
    /// @param overlay the in-memory overlay
    /// @return the system config service
    @Bean
    @ConditionalOnMissingBean(SystemConfigService.class)
    @Primary
    public SystemConfigService relaySystemConfigService(
            final InMemorySystemConfigService overlay) {
        return overlay;
    }
}
