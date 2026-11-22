/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import com.soliscode.market.api.LeaseManager;
import com.soliscode.market.matching.InMemoryLeaseManager;

/// Feature 013: standby market-data process wiring for the
/// `topology-b-marketdata-standby` profile.
///
/// T-0121 Wave 4: the QFJ `MarketDataFIXAcceptor` bean + the
/// `StandbyPromotionWatcher` that drove its lease-driven `start()`
/// retired. The Artio-backed acceptor (`MarketDataArtioAcceptor`,
/// wired by `MdArtioLibraryConfiguration`) now owns MD lifecycle.
/// A standby-shaped equivalent of the promotion watcher will land
/// alongside T-0123's session-layer Artio migration; until then the
/// `topology-b-marketdata-standby` profile boots the engine eagerly
/// just like the primary.
@Configuration
@Profile("topology-b-marketdata-standby")
public class MarketDataStandbyConfiguration {

    /// Creates the standby market-data configuration.
    public MarketDataStandbyConfiguration() {}

    /// Provides the market-data lease manager for the standby process.
    ///
    /// @return the market-data lease manager (starting not-held)
    @Bean
    public LeaseManager marketDataLeaseManager() {
        InMemoryLeaseManager mgr = new InMemoryLeaseManager();
        mgr.release(mgr.currentFencingToken()); // start not-held
        return mgr;
    }
}
