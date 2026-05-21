package com.soliscode.market.app;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.retry.annotation.EnableRetry;
import org.springframework.scheduling.annotation.EnableScheduling;

/// Spring Boot entry point for the electronic market application.
///
/// Sets the active Spring profile from the `market.topology` system property or
/// `MARKET_TOPOLOGY` environment variable, then delegates to Spring Boot. The profile
/// activates the correct topology-specific configuration class
/// (`config.TopologyAConfiguration` or `config.TopologyBCConfiguration`).
///
/// Spring annotations are confined to this module; domain modules
/// (`market-session`, `market-matching`, etc.) are annotation-free.
@SpringBootApplication
@EnableConfigurationProperties(MarketProperties.class)
@EnableRetry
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

        /// Read topology from system property or environment variable.
        String topology = System.getProperty("market.topology",
                System.getenv().getOrDefault("MARKET_TOPOLOGY", "SINGLE_PROCESS"));

        /// Map topology enum value to Spring profile name. For `ROLE_DRIVEN`,
        /// the orchestrator supplies the role profile (e.g. `matching-primary`)
        /// via `--spring.profiles.active` and no topology profile is injected.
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
