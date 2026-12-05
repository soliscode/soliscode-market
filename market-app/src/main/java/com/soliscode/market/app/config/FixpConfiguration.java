/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.ContextRefreshedEvent;
import org.springframework.core.env.Environment;

import com.soliscode.market.api.SessionProtocol;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.refdata.InMemoryMembershipService;
import com.soliscode.market.session.ArtioMarketAcceptor;
import com.soliscode.market.session.AuthFailureThrottler;
import com.soliscode.market.session.PasswordAuthenticator;
import com.soliscode.market.session.SessionRegistry;
import com.soliscode.market.session.SessionRegistry.SessionInfo;
import com.soliscode.market.session.fixp.FixpAcceptor;
import com.soliscode.market.session.fixp.FixpAuthenticator;
import com.soliscode.market.session.fixp.FixpEvictionListener;
import com.soliscode.market.session.fixp.FixpOrderEntry;
import com.soliscode.market.session.fixp.FixpOrderRequests;
import com.soliscode.market.session.fixp.FixpSession;
import com.soliscode.market.session.fixp.FixpStores;
import com.soliscode.market.session.fixp.RingFixpMessageStore.Geometry;
import com.soliscode.market.session.fixp.SbeReportEncoder;

/// T-0439 (Feature 042): the binary order-entry acceptor (FIXP 1.1 with SBE), when
/// `market.order-entry.fixp.enabled=true` ([FixpProperties]).
///
/// - **Sessions.** Every configured session whose `protocol` is `FIXP`, from `market.firms[].sessions[]`,
///   `market.sessions.list[]` or `market_sessions`, each opened over its stores: on the heap in
///   Topology A (`market.topology=SINGLE_PROCESS`), in mapped files under
///   `market.persistence.session-path` otherwise, reopened at a restart (RTX-6).
/// - **Thread** (decision 3). [FixpAcceptor#poll] runs on the order-entry library poller's thread,
///   after the throttle's duty cycle (`SessionArtioLibraryConfiguration.artioOeLibraryPoller`); the
///   outbound poller reaches each session through its sink (`SessionConfiguration`).
/// - **CompIDs.** Two FIXP sessions whose CompIDs differ only in case are refused before either is
///   opened (SET-1).
/// - **Port** (SET-1, decision 16). [FixpBinder] refuses start-up when the binary port equals a port
///   another acceptor or server of the process is configured to listen on ([BoundPorts#planned]),
///   then binds it once the context is refreshed; a cold spare (`market.session.mode=COLD_SPARE`)
///   binds it when named active, with the FIX order-entry acceptor (`SessionColdSpareConfiguration`).
///
/// The settings' other start-up refusals (SET-1's protocol, SET-4, SET-5, the field limits, the open orders) are
/// [com.soliscode.market.app.FixpSettingsValidator]'s.
@Configuration
@Profile("session-active")
@ConditionalOnProperty(name = "market.order-entry.fixp.enabled", havingValue = "true")
public class FixpConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(FixpConfiguration.class);

    /// Creates the configuration.
    public FixpConfiguration() {
    }

    /// The configured FIXP sessions, opened over their stores.
    ///
    /// @param registry the configured sessions (seeded from every source first)
    /// @param properties the binary order-entry settings
    /// @param topology the deployment topology, which chooses the stores
    /// @param sessionPath `market.persistence.session-path`, where the mapped stores are kept
    /// @param venueClock the venue clock, for each message's sending time
    /// @param environment the matching shards a journal position is kept for
    /// @return the sessions
    @Bean(destroyMethod = "")
    @DependsOn({"membershipBootstrap", "firmConfigLoader"})
    public FixpSessions fixpSessions(final SessionRegistry registry, final FixpProperties properties,
            final TopologyProperties topology,
            final @Value("${market.persistence.session-path:}") String sessionPath,
            final VenueClock venueClock, final Environment environment) {
        FixpStores stores = stores(properties, topology.topology(), sessionPath,
                EodConfiguration.matchingShards(environment), onCluster(environment));
        List<SessionInfo> configured = new ArrayList<>();
        for (final SessionInfo info : registry.sessions()) {
            if (info.protocol() == SessionProtocol.FIXP) {
                configured.add(info);
            }
        }
        refuseCaseCollisions(configured);
        List<FixpSession> sessions = new ArrayList<>();
        boolean cluster = onCluster(environment);
        for (final SessionInfo info : configured) {
            FixpSession session = FixpSession.open(info, stores, venueClock);
            if (cluster) {
                // T-0513: the read-back puts the session's waiting reports into this store, and the
                // client's Negotiate carries them over.
                session.startStore();
            }
            sessions.add(session);
        }
        LOG.info("FIXP: {} configured session(s)", sessions.size());
        return new FixpSessions(List.copyOf(sessions));
    }

    /// Whether the process is a client of a matching cluster.
    ///
    /// @param environment the venue's configuration
    /// @return whether `market.transport.matching-channel.type` is `CLUSTER`
    static boolean onCluster(final Environment environment) {
        return "CLUSTER".equalsIgnoreCase(environment.getProperty("market.transport.matching-channel.type", ""));
    }

    /// SET-1: refuses two FIXP sessions whose CompIDs differ only in case before either is opened,
    /// since their files would share one directory on a case-insensitive file system (`FixpFiles`).
    ///
    /// @param sessions the configured FIXP sessions
    /// @throws IllegalStateException naming both CompIDs if two differ only in case
    static void refuseCaseCollisions(final List<SessionInfo> sessions) {
        Map<String, SessionInfo> byFolded = new HashMap<>();
        for (final SessionInfo info : sessions) {
            SessionInfo other = byFolded.putIfAbsent(info.targetCompId().toLowerCase(Locale.ROOT), info);
            if (other == null) {
                continue;
            }
            throw new IllegalStateException(other.targetCompId().equals(info.targetCompId())
                    ? "FIXP session " + info.targetCompId() + " is configured twice, under acceptor CompIDs "
                    + other.senderCompId() + " and " + info.senderCompId()
                    + "; a FIXP session's CompID names one session (Feature 042 SET-1)"
                    : "FIXP sessions " + other.targetCompId() + " and " + info.targetCompId() + " have CompIDs that "
                    + "differ only in case; their files would share one directory (Feature 042 SET-1)");
        }
    }

    /// The stores of the topology: Topology A's on the heap, B's and C's mapped.
    ///
    /// @param properties the retention settings
    /// @param topology the deployment topology, or `null` (Topology A)
    /// @param sessionPath `market.persistence.session-path`, or blank
    /// @param shards the matching shards
    /// @param onCluster whether the process is a client of a matching cluster: a gateway there
    ///        keeps nothing that is not made from a shard's log, each of its starts gives a FIXP
    ///        session a new store, which the read-back fills, and a client negotiates again
    ///        (T-0513, ADR 056 section 5)
    /// @return the stores
    /// @throws IllegalStateException if the stores are mapped and no session path is given
    static FixpStores stores(final FixpProperties properties, final @Nullable MarketTopology topology,
            final String sessionPath, final int shards, final boolean onCluster) {
        FixpProperties.Retention retention = properties.retentionOrDefault();
        if (onCluster && topology != null && topology != MarketTopology.SINGLE_PROCESS) {
            LOG.warn("FIXP: on a matching cluster the sessions' stores are kept in memory, and are new at "
                    + "every start of the gateway (ADR 056); market.persistence.session-path is not used for them");
        }
        if (onCluster || topology == null || topology == MarketTopology.SINGLE_PROCESS) {
            return FixpStores.inMemory(Geometry.of(retention.maxMessagesOrDefault(),
                    retention.memoryMaxBytesOrDefault(), shards), FixpEvictionListener.warning());
        }
        Path path = SessionArtioLibraryConfiguration.sessionPath(sessionPath);
        if (path == null) {
            throw new IllegalStateException("market.order-entry.fixp.enabled=true in topology " + topology
                    + " needs market.persistence.session-path, where the FIXP sessions' stores are kept");
        }
        return FixpStores.mapped(path, Geometry.of(retention.maxMessagesOrDefault(), retention.maxBytesOrDefault(),
                shards), FixpEvictionListener.warning());
    }

    /// The FIXP sessions' per-session behaviour: their registration with the order-entry acceptor,
    /// the throttle, the shared order-entry core (requests and the throttle's replies) and their
    /// sinks.
    ///
    /// @param acceptor the FIX order-entry acceptor, whose sessions, throttle and core FIXP shares
    /// @param sessions the configured FIXP sessions
    /// @return the behaviour
    @Bean
    public FixpOrderEntry fixpOrderEntry(final @Qualifier("artioMarketAcceptor") ArtioMarketAcceptor acceptor,
            final FixpSessions sessions) {
        FixpOrderRequests requests = new FixpOrderRequests(acceptor.orderEntryCore());
        return new FixpOrderEntry(acceptor.orderEntrySessions(), sessions.list(), requests, requests,
                SbeReportEncoder::new);
    }

    /// The acceptor, unbound ([FixpBinder] binds it). Closed with the context, after the library
    /// poller that polls it has stopped; it closes the sessions' state and stores.
    ///
    /// @param properties the binary order-entry settings
    /// @param sessions the configured FIXP sessions
    /// @param passwordAuthenticator the credentials, as for FIX
    /// @param authFailureThrottler the failure lockout, shared with FIX
    /// @param acceptor the FIX order-entry acceptor, whose logon gates FIXP shares
    /// @param venueClock the venue clock, for the timestamp window
    /// @param orderEntry the FIXP sessions' per-session behaviour
    /// @param membership the sessions an operator changes at runtime (Codex's review): a FIXP one
    ///        removed is ended and refused, as a removed FIX session is logged out, and its CompID
    ///        is not given to a session added
    /// @return the acceptor
    @Bean(destroyMethod = "close")
    @DependsOn("orderContextRecovery") // T-0182
    public FixpAcceptor fixpAcceptor(final FixpProperties properties, final FixpSessions sessions,
            final PasswordAuthenticator passwordAuthenticator, final AuthFailureThrottler authFailureThrottler,
            final @Qualifier("artioMarketAcceptor") ArtioMarketAcceptor acceptor, final VenueClock venueClock,
            final FixpOrderEntry orderEntry, final InMemoryMembershipService membership) {
        FixpAcceptor fixp = new FixpAcceptor(properties.settings(), sessions.list(),
                new FixpAuthenticator(passwordAuthenticator, authFailureThrottler), acceptor.logonGates(), venueClock,
                System::nanoTime, orderEntry, orderEntry);
        bindToMembership(membership, fixp, orderEntry);
        // T-0522 (ADR 057, section 5): on a matching cluster the gateway serves only its own sessions.
        if (acceptor.sessionIds().onCluster()) {
            fixp.ownGateway(acceptor.sessionIds().producer());
        }
        return fixp;
    }

    /// Ties the FIXP sessions to the operator's session changes (Codex's review): one removed
    /// (`MembershipService.removeSession`) is ended and refused, and no session added at runtime may
    /// take a configured FIXP session's client CompID, removed or not, since its sink stays routable
    /// by that CompID (SET-1).
    ///
    /// @param membership the sessions
    /// @param fixp the acceptor
    /// @param orderEntry the FIXP sessions' sinks, by client CompID
    static void bindToMembership(final InMemoryMembershipService membership, final FixpAcceptor fixp,
            final FixpOrderEntry orderEntry) {
        membership.setReservedClientCompIds(compId -> orderEntry.sink(compId) != null);
        // A removed session's orders are left, as a removed FIX session's are (disconnectSession marks
        // it displaced): MembershipBootstrap's listener, registered first (fixpSessions is
        // @DependsOn("membershipBootstrap"), whose @PostConstruct registers it), unregisters the
        // session before this one asks for the end, so cancel on disconnect finds no session.
        membership.onSessionRemoved((session, by, reason) -> {
            if (session.protocol() == SessionProtocol.FIXP) {
                fixp.remove(session.targetCompId());
            }
        });
    }

    /// Checks the binary port against the process's other ports, then binds it (SET-1).
    ///
    /// @param acceptor the acceptor
    /// @param properties the port and address
    /// @param boundPorts the ports the process's other acceptors and servers listen on; the binary
    ///        port is recorded there once bound
    /// @param sessionMode `ACTIVE` (the default) or `COLD_SPARE`, which binds only when named active
    /// @param readBack the gateway's read-back, on a matching cluster (T-0513)
    /// @return the binder
    @Bean
    @DependsOn("orderContextRecovery") // T-0182
    public FixpBinder fixpBinder(final FixpAcceptor acceptor, final FixpProperties properties,
            final BoundPorts boundPorts, final @Value("${market.session.mode:ACTIVE}") String sessionMode,
            final ObjectProvider<GatewayReadBack> readBack) {
        boolean coldSpare = "COLD_SPARE".equalsIgnoreCase(sessionMode);
        if (!coldSpare) {
            // T-0513 (ADR 056, section 4): the state is read back before either acceptor is bound.
            readBack.ifAvailable(GatewayReadBack::run);
        }
        BoundPorts.requireReportable(BoundPorts.FIXP, properties.portOrDefault(), !coldSpare,
                "a cold-spare session process binds its binary order-entry acceptor only when it takes over");
        return new FixpBinder(acceptor, properties.bindHostOrDefault(), properties.portOrDefault(), boundPorts,
                coldSpare);
    }

    /// The configured FIXP sessions.
    ///
    /// @param list the sessions, in the registry's order
    public record FixpSessions(List<FixpSession> list) { }

    /// Binds the binary order-entry port: checked against the process's other ports once every
    /// acceptor and server has been created, and bound then, or, on a cold spare, when the process is
    /// named active ([#bind]).
    ///
    /// Thread safety: [#bind] may be called on any thread, and binds once.
    public static final class FixpBinder implements ApplicationListener<ContextRefreshedEvent> {

        private final FixpAcceptor acceptor;
        private final String bindHost;
        private final int port;
        private final BoundPorts boundPorts;
        private final boolean deferred;
        private boolean checked;
        private boolean bound;
        private boolean refreshed;
        private boolean bindRequested;

        /// Creates a binder.
        ///
        /// @param acceptorArg the acceptor
        /// @param bindHostArg the address it listens on
        /// @param portArg the binary port; `0` binds a free one
        /// @param boundPortsArg the process's other ports; the binary port is recorded there
        /// @param deferredArg whether the bind waits until the process is named active
        public FixpBinder(final FixpAcceptor acceptorArg, final String bindHostArg, final int portArg,
                final BoundPorts boundPortsArg, final boolean deferredArg) {
            this.acceptor = acceptorArg;
            this.bindHost = bindHostArg;
            this.port = portArg;
            this.boundPorts = boundPortsArg;
            this.deferred = deferredArg;
        }

        @Override
        public synchronized void onApplicationEvent(final ContextRefreshedEvent event) {
            refreshed = true;
            check();
            if (!deferred || bindRequested) {
                bind();
            }
        }

        /// Refuses a binary port another acceptor or server of the process is configured to listen on.
        ///
        /// @throws IllegalStateException if one is
        public synchronized void check() {
            if (checked) {
                return;
            }
            List<String> clashes = clashes(port, boundPorts.planned());
            if (!clashes.isEmpty()) {
                throw new IllegalStateException(BoundPorts.FIXP + "=" + port + " is also "
                        + String.join(" and ", clashes)
                        + "; the binary order-entry port must differ from every other port the process binds");
            }
            checked = true;
        }

        /// Binds the acceptor once, after the check. Asked before the context is refreshed (a cold spare
        /// already named active when its controller starts, while the beans are still being created),
        /// the bind waits for the refresh, when every port is planned and the start-up checks have run.
        public synchronized void bind() {
            if (bound) {
                return;
            }
            if (!refreshed) {
                bindRequested = true;
                return;
            }
            check();
            acceptor.bind(new InetSocketAddress(bindHost, port));
            boundPorts.bound(BoundPorts.FIXP, acceptor.localPort());
            bound = true;
        }

        /// Whether the acceptor is bound.
        ///
        /// @return whether it is
        public synchronized boolean isBound() {
            return bound;
        }

        /// The other ports' keys that name the binary port, sorted.
        ///
        /// @param port the binary port; `0` clashes with nothing
        /// @param planned the other acceptors' and servers' ports by key
        /// @return the keys, each as `key`
        static List<String> clashes(final int port, final Map<String, Integer> planned) {
            List<String> clashes = new ArrayList<>();
            if (port == 0) {
                return clashes;
            }
            for (final Map.Entry<String, Integer> entry : planned.entrySet()) {
                if (!BoundPorts.FIXP.equals(entry.getKey()) && entry.getValue() == port) {
                    clashes.add(entry.getKey());
                }
            }
            clashes.sort(null);
            return clashes;
        }
    }
}
