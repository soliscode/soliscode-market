/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import com.soliscode.market.api.LeaseManager;
import com.soliscode.market.matching.InMemoryLeaseManager;

/// Role-gated source of the market-data transport-tier beans for
/// market-data-only JVMs (T-0091 Phase B-4 follow-on).
///
/// **Activation**: only when `market.topology=ROLE_DRIVEN` AND the
/// `market-data-primary` or `market-data-standby` profile is active. Mirrors
/// [MatchingTransportConfiguration]'s activation guard — the property guard
/// prevents `BeanDefinitionOverrideException` with `TopologyBCConfiguration`
/// in single-JVM mode.
///
/// **v1 scope**: provides `marketDataLeaseManager` for the market-data role's
/// JVM. Real lease coordination across JVMs is the `EtcdLeaseManager` work
/// (Topology C+).
@Configuration
@Profile({"market-data-primary", "market-data-standby"})
@ConditionalOnProperty(name = "market.topology", havingValue = "ROLE_DRIVEN")
public class MarketDataTransportConfiguration {

    /// Creates the market-data role transport-tier fallback configuration.
    public MarketDataTransportConfiguration() {}

    /// Market-data-side lease manager. In-memory placeholder; real
    /// cross-JVM lease coordination is `EtcdLeaseManager` (Topology C+).
    ///
    /// @return the in-memory market-data lease manager
    @Bean
    public LeaseManager marketDataLeaseManager() {
        return new InMemoryLeaseManager();
    }
}
