/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableScheduling;

import com.soliscode.market.app.config.AdminProperties;
import com.soliscode.market.app.config.ClockProperties;
import com.soliscode.market.app.config.CodecProperties;
import com.soliscode.market.app.config.ConfigSourceProperties;
import com.soliscode.market.app.config.DropCopyProperties;
import com.soliscode.market.app.config.EodProperties;
import com.soliscode.market.app.config.FeaturesProperties;
import com.soliscode.market.app.config.FirmsProperties;
import com.soliscode.market.app.config.FixpProperties;
import com.soliscode.market.app.config.InstrumentGroupsProperties;
import com.soliscode.market.app.config.InstrumentsProperties;
import com.soliscode.market.app.config.LeaseProperties;
import com.soliscode.market.app.config.MarketDataProperties;
import com.soliscode.market.app.config.MatchingProperties;
import com.soliscode.market.app.config.MetricsProperties;
import com.soliscode.market.app.config.OrderEntryProperties;
import com.soliscode.market.app.config.PersistenceProperties;
import com.soliscode.market.app.config.PreTradeProperties;
import com.soliscode.market.app.config.QuiescenceProperties;
import com.soliscode.market.app.config.RateLimitProperties;
import com.soliscode.market.app.config.RfqProperties;
import com.soliscode.market.app.config.RiskProperties;
import com.soliscode.market.app.config.SequencerProperties;
import com.soliscode.market.app.config.SessionStoreProperties;
import com.soliscode.market.app.config.SessionsProperties;
import com.soliscode.market.app.config.TopologyProperties;
import com.soliscode.market.app.config.TradingScheduleProperties;
import com.soliscode.market.app.config.TransportProperties;

/// Spring Boot entry point for the electronic market application.
///
/// Sets the active Spring profile from the `market.topology` system property or
/// `MARKET_TOPOLOGY` environment variable, then delegates to Spring Boot. The profile
/// activates the correct topology-specific configuration class
/// (`config.TopologyAConfiguration` or `config.TopologyBCConfiguration`).
///
/// Spring annotations are confined to this module; domain modules
/// (`market-session`, `market-matching`, etc.) are annotation-free.
///
/// T-0145: the former monolithic `MarketProperties` root is split into
/// per-subsystem `@ConfigurationProperties` records, all registered here.
@SpringBootApplication
@EnableConfigurationProperties({
        TopologyProperties.class,
        ConfigSourceProperties.class,
        MatchingProperties.class,
        OrderEntryProperties.class,
        FixpProperties.class,
        MarketDataProperties.class,
        PreTradeProperties.class,
        TransportProperties.class,
        CodecProperties.class,
        MetricsProperties.class,
        PersistenceProperties.class,
        SessionsProperties.class,
        SessionStoreProperties.class,
        RfqProperties.class,
        LeaseProperties.class,
        SequencerProperties.class,
        AdminProperties.class,
        RateLimitProperties.class,
        RiskProperties.class,
        DropCopyProperties.class,
        ClockProperties.class,
        EodProperties.class,
        InstrumentsProperties.class,
        FirmsProperties.class,
        TradingScheduleProperties.class,
        QuiescenceProperties.class,
        InstrumentGroupsProperties.class,
        FeaturesProperties.class
})
@EnableScheduling
public final class MarketApplication {

    private MarketApplication() {
        // Spring Boot entry point; not instantiated.
    }

    /// Application entry point.
    ///
    /// @param args command line arguments
    public static void main(final String[] args) {
        SpringApplication app = new SpringApplication(MarketApplication.class);

        // Read topology from system property or environment variable.
        String topology = System.getProperty("market.topology",
                System.getenv().getOrDefault("MARKET_TOPOLOGY", "SINGLE_PROCESS"));

        // Map topology enum value to Spring profile name. For `ROLE_DRIVEN`,
        // the orchestrator supplies the role profile (e.g. `matching-primary`)
        // via `--spring.profiles.active` and no topology profile is injected.
        if ("ROLE_DRIVEN".equals(topology)) {
            app.run(args);
            return;
        }

        String profile = switch (topology) {
            case "SINGLE_PROCESS"               -> "topology-a";
            case "MULTI_PROCESS_LOCAL"          -> "topology-b";
            case "MULTI_PROCESS_LOCAL_PRIMARY"  -> "topology-b-primary";
            case "MULTI_MACHINE"                -> "topology-c";
            case "MULTI_MACHINE_PRIMARY"        -> "topology-c-primary";
            default -> throw new IllegalArgumentException("Unknown topology: " + topology);
        };

        app.setAdditionalProfiles(profile);
        app.run(args);
    }
}
