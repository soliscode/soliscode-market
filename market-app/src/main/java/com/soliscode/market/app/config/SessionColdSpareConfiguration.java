/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import com.soliscode.market.session.SessionBindingSource;
import com.soliscode.market.session.SessionColdSpareController;

/// T-0092 (Feature 036 §7, Topology D) — a session process in cold-spare mode
/// (`market.session.mode=COLD_SPARE`): started in full, its FIX order-entry acceptor unbound
/// until the orchestrator names its host as the region's active session.
///
/// | Key | |
/// |-----|---|
/// | `market.session.cold-spare.host-id` | this process's host, as the manifest names it (required) |
/// | `market.session.cold-spare.region` | the venue's region (required) |
/// | `market.session.cold-spare.etcd-endpoints` | the orchestrator's etcd (required) |
/// | `market.session.cold-spare.key-prefix` | the binding records' prefix; default `/market/orchestrator/session/` |
///
/// The orchestrator's `ManifestHostResolver` sets them for the `session-cold-spare` role.
@Configuration
@Profile("session-active")
@ConditionalOnProperty(name = "market.session.mode", havingValue = "COLD_SPARE")
public class SessionColdSpareConfiguration {

    /// Creates the configuration.
    public SessionColdSpareConfiguration() {
    }

    /// The region's active binding, from etcd.
    ///
    /// @param endpoints etcd endpoints
    /// @param keyPrefix the binding records' prefix
    /// @param region the venue's region
    /// @return the binding source
    @Bean(destroyMethod = "")
    public SessionBindingSource sessionBindingSource(
            final @Value("${market.session.cold-spare.etcd-endpoints}") String endpoints,
            final @Value("${market.session.cold-spare.key-prefix:/market/orchestrator/session/}") String keyPrefix,
            final @Value("${market.session.cold-spare.region}") String region) {
        return new EtcdSessionBindingSource(endpoints, keyPrefix, region);
    }

    /// The controller: binds the order-entry acceptor when this host is named active. It closes
    /// the binding source. T-0269 (ADR 043): with the session replication, the spare takes the
    /// active's sessions over first.
    ///
    /// @param hostId this process's host
    /// @param source the region's active binding
    /// @param oeBinder the order-entry engine's binder (left unbound at start in this mode)
    /// @param replication the session replication, where it is enabled
    /// @param fixpBinder T-0439 (Feature 042 decision 16): the binary order-entry acceptor's binder, where
    ///        it is enabled, bound in the same step as the FIX order-entry acceptor
    /// @return the controller
    @Bean(initMethod = "start", destroyMethod = "close")
    public SessionColdSpareController sessionColdSpareController(
            final @Value("${market.session.cold-spare.host-id}") String hostId,
            final SessionBindingSource source,
            final @Qualifier("artioOeEngineBinder") SessionArtioLibraryConfiguration.EngineBinder oeBinder,
            final ObjectProvider<SessionReplication> replication,
            final ObjectProvider<FixpConfiguration.FixpBinder> fixpBinder) {
        return new SessionColdSpareController(hostId, source, takeOver(replication, oeBinder, fixpBinder));
    }

    /// What a cold spare does when named active: takes the active's sessions over (with the session
    /// replication), binds the FIX order-entry acceptor, then the binary one (T-0439).
    ///
    /// @param replication the session replication, where it is enabled
    /// @param oeBinder the order-entry engine's binder
    /// @param fixpBinder the binary order-entry acceptor's binder, where it is enabled
    /// @return the action
    static Runnable takeOver(final ObjectProvider<SessionReplication> replication,
            final SessionArtioLibraryConfiguration.EngineBinder oeBinder,
            final ObjectProvider<FixpConfiguration.FixpBinder> fixpBinder) {
        return () -> {
            SessionReplication r = replication.getIfAvailable();
            if (r != null) {
                r.takeOver();
            }
            oeBinder.bindWhenLibraryConnected();
            FixpConfiguration.FixpBinder fixp = fixpBinder.getIfAvailable();
            if (fixp != null) {
                fixp.bind();
            }
        };
    }
}
