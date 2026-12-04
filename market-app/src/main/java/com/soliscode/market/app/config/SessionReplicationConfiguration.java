/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

import com.soliscode.market.session.ArtioMarketAcceptor;
import com.soliscode.market.session.ArtioOutboundEventPoller;
import com.soliscode.market.session.ExecIdGenerator;
import com.soliscode.market.session.GtdExpiryMonitor;
import com.soliscode.market.session.OrderContextStore;
import com.soliscode.market.session.OrderEntryAuthenticationStrategy;
import com.soliscode.market.session.ReplicaRouting;

import io.aeron.CommonContext;
import io.aeron.driver.MediaDriver;
import io.micrometer.core.instrument.MeterRegistry;
import uk.co.real_logic.artio.library.FixLibrary;

/// T-0269 (ADR 043) — the order-entry session replication of Topology D
/// (`market.session.replication.enabled=true`, [SessionReplicationSettings]): the session process's
/// archive, the poller's routing (a spare follows its active), and the replication itself
/// ([SessionReplication]). The orchestrator's `ManifestHostResolver` enables it for both session
/// roles of Topology D.
@Configuration
@Profile("session-active")
@ConditionalOnProperty(name = "market.session.replication.enabled", havingValue = "true")
public class SessionReplicationConfiguration {

    /// Creates the configuration.
    public SessionReplicationConfiguration() {
    }

    /// The replication settings.
    ///
    /// @param environment the venue's configuration
    /// @return the settings
    @Bean
    public SessionReplicationSettings sessionReplicationSettings(final Environment environment) {
        return SessionReplicationSettings.of(environment);
    }

    /// The session process's archive, on the order-entry engine's media driver.
    ///
    /// @param settings the replication settings
    /// @param properties the Artio settings (the driver's directory)
    /// @param mediaDriver the embedded driver, where the process has one
    /// @return the archive
    @Bean(destroyMethod = "close")
    public SessionReplicationArchive sessionReplicationArchive(final SessionReplicationSettings settings,
            final ArtioProperties properties, final @Autowired(required = false) MediaDriver mediaDriver) {
        return new SessionReplicationArchive(settings, aeronDirectory(mediaDriver, properties));
    }

    /// The media driver the archive runs on: the embedded one, else `market.artio.aeron-directory`,
    /// else Aeron's default.
    ///
    /// @param mediaDriver the embedded driver, where the process has one
    /// @param properties the Artio settings
    /// @return the driver's directory
    static String aeronDirectory(final @Nullable MediaDriver mediaDriver, final ArtioProperties properties) {
        String directory = mediaDriver != null ? mediaDriver.aeronDirectoryName() : properties.aeronDirectory();
        return directory == null || directory.isBlank() ? CommonContext.getAeronDirectoryName() : directory;
    }

    /// The poller's routing: a cold spare follows its active's journal; the active routes as ever.
    ///
    /// @param sessionMode `ACTIVE` or `COLD_SPARE`
    /// @param cluster the matching cluster channel
    /// @return the routing
    @Bean
    public ReplicaRouting replicaRouting(final @Value("${market.session.mode:ACTIVE}") String sessionMode,
            final MatchingChannelCluster cluster) {
        return "COLD_SPARE".equalsIgnoreCase(sessionMode) ? new FollowingRouting(cluster.shardTransports())
                : ReplicaRouting.ACTIVE;
    }

    /// The replication: the active's journal, or the spare's copy of it and its takeover.
    ///
    /// @param archive the session process's archive
    /// @param sessionMode `ACTIVE` or `COLD_SPARE`
    /// @param library the order-entry library
    /// @param acceptor the order-entry acceptor
    /// @param poller the outbound event poller
    /// @param store the order contexts
    /// @param cluster the matching cluster channel
    /// @param routing the poller's routing
    /// @param gtdExpiryMonitor the good-till-date expiry monitor, where there is one
    /// @param execIdGenerator issues the `ExecID`s of the reports the session layer makes itself
    /// @param authentication the order-entry Logon authentication
    /// @param meterRegistry the metrics registry, where there is one
    /// @return the replication
    @Bean(initMethod = "start", destroyMethod = "close")
    public SessionReplication sessionReplication(final SessionReplicationArchive archive,
            final @Value("${market.session.mode:ACTIVE}") String sessionMode,
            final @Qualifier("artioOeLibrary") FixLibrary library,
            final @Qualifier("artioMarketAcceptor") ArtioMarketAcceptor acceptor,
            final ArtioOutboundEventPoller poller,
            final OrderContextStore store,
            final MatchingChannelCluster cluster,
            final ReplicaRouting routing,
            final ObjectProvider<GtdExpiryMonitor> gtdExpiryMonitor,
            final ExecIdGenerator execIdGenerator,
            final OrderEntryAuthenticationStrategy authentication,
            final ObjectProvider<MeterRegistry> meterRegistry) {
        boolean spare = "COLD_SPARE".equalsIgnoreCase(sessionMode);
        return new SessionReplication(archive, spare, library, acceptor, poller, store, cluster.shardTransports(),
                cluster.settings().startSeconds(), routing instanceof FollowingRouting following ? following : null,
                gtdExpiryMonitor.getIfAvailable(), execIdGenerator, authentication,
                meterRegistry.getIfAvailable());
    }
}
