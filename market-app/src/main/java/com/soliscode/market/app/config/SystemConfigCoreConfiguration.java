/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.List;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.soliscode.market.api.ConfigKeyCatalog;
import com.soliscode.market.api.ConfigKeyRegistrar;
import com.soliscode.market.api.ConfigProvider;
import com.soliscode.market.api.SystemConfigService;
import com.soliscode.market.refdata.InMemoryConfigProvider;
import com.soliscode.market.refdata.InMemorySystemConfigService;

/// Always-active fallback for the `SystemConfigService` dependency surface so
/// `MarketConfigValidator` (an unconditional `@Component`) can boot in any
/// role-only JVM.
///
/// Role-specific producers win when present:
///
/// - `RiskBeansConfiguration` (gated to `session-active`) produces a seeded
///   `InMemoryConfigProvider` + an `InMemorySystemConfigService` wired around
///   it, and a `@Primary` `SystemConfigService` that wraps that with the
///   admin broadcast channel when present.
/// - `RelayConfigServiceSupport` (gated to `topology-b-relay`,
///   `topology-b-ha-relay`, `topology-b-marketdata-standby`, ...) produces a
///   relay-side `InMemorySystemConfigService` reading through the overlay.
///
/// In a multi-process JVM running only a non-session, non-relay role (e.g.
/// `matching-primary` alone), neither of those activates. Without this
/// fallback, `MarketConfigValidator`'s `SystemConfigService` autowire fails
/// at boot. The fallback's `@ConditionalOnMissingBean` means the
/// role-specific producers above continue to win in their own contexts —
/// this only fills the gap where nothing else does.
///
/// Read-only behaviour: the fallback `InMemorySystemConfigService` is wired
/// without a seeded `ConfigProvider`, so it has only the catalog's default
/// values. That's correct for non-session JVMs that don't own the typed-key
/// admin write path.
@Configuration
public class SystemConfigCoreConfiguration {

    /// Creates the core system-config fallback configuration.
    public SystemConfigCoreConfiguration() {}

    /// Fallback `ConfigProvider` for role JVMs where `RiskBeansConfiguration`
    /// (gated to `session-active`) is not active. An empty in-memory provider
    /// satisfies the autowire surface; matching-/audit-only JVMs don't write
    /// configuration through this path.
    ///
    /// @return the fallback in-memory config provider
    @Bean
    @ConditionalOnMissingBean(ConfigProvider.class)
    public ConfigProvider coreConfigProvider() {
        return new InMemoryConfigProvider();
    }

    /// Fallback `ConfigKeyCatalog` aggregating every discovered
    /// `ConfigKeyRegistrar` bean. Defers to role-specific producers when
    /// they activate (`RiskBeansConfiguration` / `RelayConfigServiceSupport`).
    ///
    /// @param registrars all discovered config-key registrar beans
    /// @return the aggregated config-key catalog
    @Bean
    @ConditionalOnMissingBean(ConfigKeyCatalog.class)
    public ConfigKeyCatalog coreConfigKeyCatalog(final List<ConfigKeyRegistrar> registrars) {
        return new ConfigKeyCatalogImpl(registrars);
    }

    /// Fallback `InMemorySystemConfigService` for role JVMs where no
    /// role-specific producer is active.
    ///
    /// @param catalog the config-key catalog
    /// @return the fallback in-memory system-config service
    @Bean
    @ConditionalOnMissingBean(InMemorySystemConfigService.class)
    public InMemorySystemConfigService coreInMemorySystemConfigService(final ConfigKeyCatalog catalog) {
        return new InMemorySystemConfigService(new InMemoryConfigProvider(), catalog);
    }

    /// Fallback `SystemConfigService` for role JVMs without a `@Primary`
    /// producer. Returns the bare `InMemorySystemConfigService` (no admin
    /// broadcast channel).
    ///
    /// @param in the in-memory system-config service to wrap
    /// @return the fallback system-config service
    @Bean
    @ConditionalOnMissingBean(SystemConfigService.class)
    public SystemConfigService coreSystemConfigService(final InMemorySystemConfigService in) {
        return in;
    }
}
