package com.soliscode.market.app.config;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

import com.soliscode.market.session.ArtioMarketAcceptor;

import uk.co.real_logic.artio.library.FixLibrary;

/// T-0257: wires the venue's readiness signal ([VenueReadiness]).
///
/// `market.readiness-file` (no default): where the readiness file is written. Without it the
/// venue only logs `VENUE_READY`. `market.readiness-timeout-seconds` (default 60): how long
/// after start-up the venue waits for its libraries and recovery before it reports that it is
/// not ready.
@Configuration
public class VenueReadinessConfiguration {

    /// Creates the readiness configuration.
    public VenueReadinessConfiguration() {}

    /// The readiness signal: every Artio library connected to its engine, and the order-entry
    /// acceptor's recovery complete, where the process has them.
    ///
    /// @param file `market.readiness-file`, or empty for none
    /// @param timeoutSeconds `market.readiness-timeout-seconds`
    /// @param libraries the process's Artio libraries
    /// @param acceptor the order-entry acceptor, where this process has one
    /// @param clusterFeed T-0266: a market-data process's feed from the matching cluster, ready once
    ///        every shard's books have arrived
    /// @param environment the ports, for the file and the log line
    /// @return the readiness signal
    @Bean
    public VenueReadiness venueReadiness(
            final @Value("${market.readiness-file:}") String file,
            final @Value("${market.readiness-timeout-seconds:60}") long timeoutSeconds,
            final ObjectProvider<FixLibrary> libraries,
            final ObjectProvider<ArtioMarketAcceptor> acceptor,
            final ObjectProvider<MarketDataClusterFeed> clusterFeed,
            final Environment environment) {
        List<BooleanSupplier> conditions = new ArrayList<>();
        libraries.orderedStream().forEach(library -> conditions.add(library::isConnected));
        acceptor.ifAvailable(a -> conditions.add(a::isRecoveryComplete));
        clusterFeed.ifAvailable(feed -> conditions.add(feed::ready));
        String description = "order-entry-port=" + environment.getProperty("market.order-entry.port", "none")
                + ", market-data-port=" + environment.getProperty("market.market-data.port", "none");
        // ADR 041 (T-0092): a matching cluster member is ready once it has joined the cluster and
        // caught up, which may be long after its start (it needs a majority of the members); it
        // writes the readiness file itself (ClusterMemberConfiguration).
        boolean clusterMember = environment.acceptsProfiles(Profiles.of("matching-member"));
        return new VenueReadiness(file.isBlank() || clusterMember ? null : Path.of(file), conditions,
                Duration.ofSeconds(timeoutSeconds), description);
    }

    /// Reports the venue ready once the application has started (after every start-up runner).
    ///
    /// @param readiness the readiness signal
    /// @return the listener
    @Bean
    public ApplicationListener<ApplicationReadyEvent> venueReadyListener(final VenueReadiness readiness) {
        return event -> readiness.markReady();
    }

    /// Withdraws the readiness signal as soon as the venue begins to stop.
    ///
    /// @param readiness the readiness signal
    /// @return the listener
    @Bean
    public ApplicationListener<ContextClosedEvent> venueStoppingListener(final VenueReadiness readiness) {
        return event -> readiness.markStopping();
    }
}
