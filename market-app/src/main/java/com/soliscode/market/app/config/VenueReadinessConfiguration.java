/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalInt;
import java.util.function.BooleanSupplier;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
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
///
/// T-0270: the ports it reports are those bound ([BoundPorts]): `order-entry-port`,
/// `market-data-port`, `drop-copy-port` (where drop copy is enabled) and `http-port` (where the
/// process has a web server). A port given as `0` is reported as the one the venue chose.
@Configuration
@Import(BoundPortsConfiguration.class)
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
    /// @param dropCopyReader the drop-copy role's reader, where this is one (T-0606)
    /// @param dropCopyRfqReader the drop-copy role's reader of RFQ's output, where this is one (T-0617)
    /// @param boundPorts the ports bound (T-0270)
    /// @param environment the configured ports, for those not bound
    /// @return the readiness signal
    @Bean
    public VenueReadiness venueReadiness(
            final @Value("${market.readiness-file:}") String file,
            final @Value("${market.readiness-timeout-seconds:60}") long timeoutSeconds,
            final ObjectProvider<FixLibrary> libraries,
            final ObjectProvider<ArtioMarketAcceptor> acceptor,
            final ObjectProvider<MarketDataClusterFeed> clusterFeed,
            final ObjectProvider<DropCopyRoleReader> dropCopyReader,
            final ObjectProvider<DropCopyRfqReader> dropCopyRfqReader,
            final BoundPorts boundPorts,
            final Environment environment) {
        List<BooleanSupplier> conditions = new ArrayList<>();
        libraries.orderedStream().forEach(library -> conditions.add(library::isConnected));
        acceptor.ifAvailable(a -> conditions.add(a::isRecoveryComplete));
        clusterFeed.ifAvailable(feed -> conditions.add(feed::ready));
        // T-0606 (ADR 064): the drop-copy role is ready once it has read every shard's output.
        dropCopyReader.ifAvailable(reader -> conditions.add(reader::caughtUp));
        // T-0617 (ADR 067, section 9): and RFQ's.
        dropCopyRfqReader.ifAvailable(reader -> conditions.add(reader::caughtUp));
        // ADR 041 (T-0092): a matching cluster member is ready once it has joined the cluster and
        // caught up, which may be long after its start (it needs a majority of the members); it
        // writes the readiness file itself (ClusterMemberConfiguration).
        // T-0539 (ADR 055): so does an aggregation replica, which is ready once every shard is caught
        // up with and only while none waits; it writes and removes the file itself (Replica).
        boolean writesItsOwn = environment.acceptsProfiles(Profiles.of("matching-member", "aggregation-replica"));
        return new VenueReadiness(file.isBlank() || writesItsOwn ? null : Path.of(file), conditions,
                Duration.ofSeconds(timeoutSeconds), () -> ports(boundPorts, environment));
    }

    /// The ports to report, once the venue is ready: each as bound, or as configured where this
    /// process has not bound it.
    ///
    /// @param boundPorts the ports bound
    /// @param environment the configuration
    /// @return `key=value` pairs separated by `", "`
    static String ports(final BoundPorts boundPorts, final Environment environment) {
        StringBuilder ports = new StringBuilder()
                .append("order-entry-port=").append(port(boundPorts, environment, BoundPorts.ORDER_ENTRY))
                .append(", market-data-port=").append(port(boundPorts, environment, BoundPorts.MARKET_DATA));
        if (boundPorts.port(BoundPorts.DROP_COPY).isPresent()
                || environment.getProperty("market.drop-copy.enabled", Boolean.class, false)) {
            ports.append(", drop-copy-port=").append(port(boundPorts, environment, BoundPorts.DROP_COPY));
        }
        if (boundPorts.port(BoundPorts.FIXP).isPresent()
                || environment.getProperty("market.order-entry.fixp.enabled", Boolean.class, false)) {
            // T-0439: the binary order-entry port, as bound, or as configured on a cold spare.
            ports.append(", fixp-port=").append(boundPorts.port(BoundPorts.FIXP).isPresent()
                    ? Integer.toString(boundPorts.port(BoundPorts.FIXP).getAsInt())
                    : environment.getProperty(BoundPorts.FIXP, Integer.toString(FixpProperties.DEFAULT_PORT)));
        }
        OptionalInt http = boundPorts.port(BoundPorts.HTTP);
        if (http.isPresent()) {
            ports.append(", http-port=").append(http.getAsInt());
        }
        return ports.toString();
    }

    private static String port(final BoundPorts boundPorts, final Environment environment, final String key) {
        OptionalInt bound = boundPorts.port(key);
        return bound.isPresent() ? Integer.toString(bound.getAsInt()) : environment.getProperty(key, "none");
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
