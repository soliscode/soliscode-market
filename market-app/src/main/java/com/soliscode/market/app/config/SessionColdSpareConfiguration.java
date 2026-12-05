/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
/// | `market.session.cold-spare.gateway` | T-0522: the gateway whose binding this process reads; default 1 |
/// | `market.session.cold-spare.creates-binding` | T-0522: whether it creates its gateway's binding, naming |
/// |  | itself, if none exists (a deployment's first start); default `false` |
///
/// The orchestrator's `ManifestHostResolver` sets them for the `session-cold-spare` role, and, on a
/// matching cluster (T-0522, ADR 057 section 6), for `session-active` too, with `creates-binding`:
/// every session process there binds only if its gateway's binding names it, whatever its role.
@Configuration
@Profile("session-active")
@ConditionalOnProperty(name = "market.session.mode", havingValue = "COLD_SPARE")
public class SessionColdSpareConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(SessionColdSpareConfiguration.class);

    /// Creates the configuration.
    public SessionColdSpareConfiguration() {
    }

    /// The region's active binding, from etcd.
    ///
    /// @param endpoints etcd endpoints
    /// @param keyPrefix the binding records' prefix
    /// @param region the venue's region
    /// @param gateway T-0522: the gateway whose binding is read
    /// @return the binding source
    @Bean(destroyMethod = "")
    public SessionBindingSource sessionBindingSource(
            final @Value("${market.session.cold-spare.etcd-endpoints}") String endpoints,
            final @Value("${market.session.cold-spare.key-prefix:/market/orchestrator/session/}") String keyPrefix,
            final @Value("${market.session.cold-spare.region}") String region,
            final @Value("${market.session.cold-spare.gateway:1}") int gateway) {
        return new EtcdSessionBindingSource(endpoints, keyPrefix, region, gateway);
    }

    /// The controller: binds the order-entry acceptor when this host is named active. It closes
    /// the binding source.
    ///
    /// @param hostId this process's host
    /// @param source the region's active binding
    /// @param oeBinder the order-entry engine's binder (left unbound at start in this mode)
    /// @param fixpBinder T-0439 (Feature 042 decision 16): the binary order-entry acceptor's binder, where
    ///        it is enabled, bound in the same step as the FIX order-entry acceptor
    /// @param readBack the gateway's read-back, on a matching cluster (T-0513)
    /// @param guard stops the process when a takeover's read-back fails, on a matching cluster
    /// @param createsBinding T-0522: whether this process creates its gateway's binding if none exists
    /// @return the controller
    @Bean(initMethod = "start", destroyMethod = "close")
    public SessionColdSpareController sessionColdSpareController(
            final @Value("${market.session.cold-spare.host-id}") String hostId,
            final SessionBindingSource source,
            final @Qualifier("artioOeEngineBinder") SessionArtioLibraryConfiguration.EngineBinder oeBinder,
            final ObjectProvider<FixpConfiguration.FixpBinder> fixpBinder,
            final ObjectProvider<GatewayReadBack> readBack,
            final ObjectProvider<AeronClientTerminationGuard> guard,
            final @Value("${market.session.cold-spare.creates-binding:false}") boolean createsBinding) {
        // T-0522 (ADR 057, section 6): before its epochs, the binding is read again from etcd itself.
        readBack.ifAvailable(back -> back.checkBeforeEpochs(() -> hostId.equals(source.read())));
        return new SessionColdSpareController(hostId, source,
                takeOver(() -> readBack.ifAvailable(GatewayReadBack::run), oeBinder, fixpBinder,
                        cause -> guard.ifAvailable(stop -> stop.stopToReadBack(cause))), createsBinding);
    }

    /// What a cold spare does when named active: on a matching cluster it reads its state back,
    /// which fences the gateway before it in each shard (T-0513, ADR 056 section 4); then it binds the
    /// FIX order-entry acceptor, then the binary one (T-0439).
    ///
    /// @param readBack reads the gateway's state back, where the process is on a matching cluster
    /// @param oeBinder the order-entry engine's binder
    /// A read-back that fails stops the process (T-0513): the spare has opened its epochs by then,
    /// which fenced the gateway before it, so a spare that stayed up without binding would leave
    /// order entry with no gateway. Its next start reads back again.
    ///
    /// @param fixpBinder the binary order-entry acceptor's binder, where it is enabled
    /// @param stop stops the process, with a cause for the log
    /// @return the action
    /// T-0522: returns `false`, binding nothing, when the read-back stopped before its epochs because
    /// the binding no longer names this host ([GatewayReadBack.NotNamed]); the process goes on waiting.
    static BooleanSupplier takeOver(final Runnable readBack,
            final SessionArtioLibraryConfiguration.EngineBinder oeBinder,
            final ObjectProvider<FixpConfiguration.FixpBinder> fixpBinder, final Consumer<String> stop) {
        return () -> {
            try {
                readBack.run();
            } catch (final GatewayReadBack.NotNamed e) {
                LOG.warn("Takeover not made: {}", e.getMessage());
                return false;
            } catch (final RuntimeException e) {
                LOG.error("The read-back of this spare's takeover failed: the process stops, and reads back "
                        + "again at its next start", e);
                stop.accept("the read-back of a takeover failed: " + e.getMessage());
                return true;
            }
            oeBinder.bindWhenLibraryConnected();
            FixpConfiguration.FixpBinder fixp = fixpBinder.getIfAvailable();
            if (fixp != null) {
                fixp.bind();
            }
            return true;
        };
    }
}
