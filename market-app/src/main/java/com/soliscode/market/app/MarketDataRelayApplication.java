/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Import;

import com.soliscode.market.app.config.AdminProperties;
import com.soliscode.market.app.config.ArtioInfrastructureConfiguration;
import com.soliscode.market.app.config.ConfigBroadcastConfiguration;
import com.soliscode.market.app.config.ConfigSourceProperties;
import com.soliscode.market.app.config.FirmsProperties;
import com.soliscode.market.app.config.InstrumentGroupsProperties;
import com.soliscode.market.app.config.InstrumentsProperties;
import com.soliscode.market.app.config.LeaseProperties;
import com.soliscode.market.app.config.MarketDataConfiguration;
import com.soliscode.market.app.config.MarketDataProperties;
import com.soliscode.market.app.config.MarketDataRelayAeronConfiguration;
import com.soliscode.market.app.config.MarketDataRelayConfiguration;
import com.soliscode.market.app.config.MarketDataStandbyConfiguration;
import com.soliscode.market.app.config.MatchingProperties;
import com.soliscode.market.app.config.MdArtioLibraryConfiguration;
import com.soliscode.market.app.config.MdFixConfiguration;
import com.soliscode.market.app.config.PersistenceProperties;
import com.soliscode.market.app.config.QuiescenceProperties;
import com.soliscode.market.app.config.RelayConfigServiceSupport;
import com.soliscode.market.app.config.SessionsProperties;
import com.soliscode.market.app.config.TopologyProperties;
import com.soliscode.market.app.config.TransportProperties;
import com.soliscode.market.app.membership.MembershipConfiguration;

/// Feature 026 Phase E2a: dedicated Spring Boot entry point for the
/// market-data **relay** process (Topology B/C).
///
/// Unlike `MarketApplication`, this class does NOT use
/// `@SpringBootApplication` — the default component-scan would pull in
/// matching, session, sequencer, and audit beans. The relay process is
/// market-data only; it tails a Chronicle Queue `RelayChannel`, decodes
/// inbound frames, and serves a FIX `MarketData` acceptor. It does not
/// host matching. It does not host session/order-entry. It does not host
/// the sequencer.
///
/// Wiring strategy: `@SpringBootConfiguration` + `@EnableAutoConfiguration`
/// gives us Spring Boot's infrastructure (metrics, logging, actuator) but
/// no component scan. Domain beans are wired explicitly via `@Import`:
///
/// - `MarketDataConfiguration` — the acceptor substrate (SubscriptionRegistry,
///   IoDispatcher, IoThread[], MarketDataFIXAcceptor, DepthCacheStore,
///   SnapshotEncoder, MarketDataLeaseHolder, etc.). Its class-level
///   `@Profile("!topology-b-primary & !topology-c-primary")` admits
///   `topology-b-relay` / `topology-c-relay`.
/// - `MarketDataRelayConfiguration` — the Chronicle tailer, relay-side
///   `RelayFrameDispatcher` with cache-applying DELTA routing, the
///   frame-poll loop thread, and a market-data lease manager for the
///   acceptor substrate.
///
/// Sets the profile from `market.topology` — `MULTI_PROCESS_LOCAL_RELAY`
/// → `topology-b-relay`, `MULTI_MACHINE_RELAY` → `topology-c-relay`.
@SpringBootConfiguration
@EnableAutoConfiguration
// T-0145: per-subsystem properties split — the relay context registers the
// subset of properties roots its imported configurations consume.
@EnableConfigurationProperties({
        TopologyProperties.class,
        ConfigSourceProperties.class,
        MatchingProperties.class,
        MarketDataProperties.class,
        TransportProperties.class,
        PersistenceProperties.class,
        SessionsProperties.class,
        LeaseProperties.class,
        AdminProperties.class,
        InstrumentsProperties.class,
        FirmsProperties.class,
        QuiescenceProperties.class,
        InstrumentGroupsProperties.class
})
@Import({
        MarketDataConfiguration.class,
        MarketDataRelayConfiguration.class,
        MarketDataStandbyConfiguration.class,
        MarketDataRelayAeronConfiguration.class,
        RelayConfigServiceSupport.class,
        ConfigBroadcastConfiguration.class,
        MembershipConfiguration.class,
        // T-0126 regression fix #2: the relay context is the MD acceptor host
        // in Topology B/C. Post-T-0121 Wave 4b the Artio MD stack was
        // component-scanned only by `MarketApplication` (primary), leaving
        // the relay context with no FIX engine, no FIX library, and no
        // `MarketDataArtioAcceptor` — MD subscribers connected to
        // `market.market-data.port` got connection-refused. Explicit @Import
        // here re-introduces those configs into the relay context.
        MdFixConfiguration.class,
        ArtioInfrastructureConfiguration.class,
        MdArtioLibraryConfiguration.class
})
// Not `final` — `MarketApplication`'s component-scan sweeps
// `com.soliscode.market.app` and tries to CGLIB-enhance every
// `@Configuration` it finds (indirectly, via `@SpringBootConfiguration`).
// A final class can't be enhanced, which crashes primary-context startup.
public class MarketDataRelayApplication {

    /// Protected no-op constructor — Spring Boot entry point only, not
    /// instantiated directly.
    protected MarketDataRelayApplication() {
        // Spring Boot entry point; not instantiated.
    }

    /// Application entry point.
    ///
    /// @param args command-line arguments
    public static void main(final String[] args) {
        SpringApplication app = new SpringApplication(MarketDataRelayApplication.class);

        String topology = System.getProperty("market.topology",
                System.getenv().getOrDefault("MARKET_TOPOLOGY",
                        "MULTI_PROCESS_LOCAL_RELAY"));

        String profile = switch (topology) {
            case "MULTI_PROCESS_LOCAL_RELAY" -> "topology-b-relay";
            case "MULTI_MACHINE_RELAY"       -> "topology-c-relay";
            default -> throw new IllegalArgumentException(
                    "MarketDataRelayApplication requires MULTI_PROCESS_LOCAL_RELAY "
                            + "or MULTI_MACHINE_RELAY topology; got " + topology);
        };

        app.setAdditionalProfiles(profile);
        app.run(args);
    }
}
