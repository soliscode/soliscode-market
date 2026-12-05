/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.membership;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

import jakarta.annotation.PostConstruct;

import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;

import com.soliscode.market.api.Firm;
import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.Session;
import com.soliscode.market.api.SessionType;
import com.soliscode.market.app.config.FirmsProperties;
import com.soliscode.market.app.config.GatewayCountCheck;
import com.soliscode.market.app.config.SessionsProperties;
import com.soliscode.market.refdata.InMemoryMembershipService;
import com.soliscode.market.session.ArtioMarketAcceptor;
import com.soliscode.market.session.FirmConfigLoader;
import com.soliscode.market.session.SessionRegistry;
import com.soliscode.market.transport.admin.AdminBroadcastChannel;
import com.soliscode.market.transport.admin.AdminBroadcastFrame;

import tools.jackson.databind.ObjectMapper;

/// Wires the `MembershipService` beans for Feature 031 Phase 3b.
///
/// Topology A (single process): produces a plain `InMemoryMembershipService`.
/// Topology B/C primary: wraps it in `CommandLogMembershipService` so
/// mutations also publish to the admin broadcast channel.
/// Topology B/C relay / standby: produces a plain `InMemoryMembershipService`
/// and starts a `MembershipBroadcastTailer` that populates it from the
/// channel.
///
/// YAML-configured firms (`market.firms[]`) are seeded into the service at
/// startup via `MembershipBootstrap` (primary / standalone only — relays
/// receive them through replay).
@Configuration
public class MembershipConfiguration {

    /// Creates membership configuration.
    public MembershipConfiguration() {}

    /// Creates the shared in-memory membership service. Always present;
    /// the primary-side `CommandLogMembershipService` wraps this and
    /// the relay-side `MembershipBroadcastTailer` applies to it.
    ///
    /// @param environment the venue's configuration (T-0522: `market.session.gateways`, the highest
    ///        gateway a session added at runtime may name)
    /// @return the in-memory overlay
    @Bean
    public InMemoryMembershipService inMemoryMembershipService(final Environment environment) {
        InMemoryMembershipService membership = new InMemoryMembershipService();
        membership.setGatewayCount(GatewayCountCheck.gateways(environment));
        return membership;
    }

    /// Topology B/C primary — wraps the in-memory service with the
    /// broadcast-publishing `CommandLogMembershipService`. Gated on
    /// `market.admin.broadcast.mode=PRIMARY` so relay and Topology A contexts
    /// fall through to the plain in-memory bean below.
    ///
    /// @param inner   in-memory overlay
    /// @param channel primary-side admin broadcast channel (writer)
    /// @param mapper  Jackson mapper
    /// @return the primary-facing service wrapping `inner`
    @Bean
    @Primary
    @ConditionalOnExpression(
            "'${market.admin.broadcast.mode:}'.equals('PRIMARY')")
    public MembershipService primaryMembershipService(
            final InMemoryMembershipService inner,
            final AdminBroadcastChannel channel,
            final ObjectMapper mapper) {
        return new CommandLogMembershipService(inner, channel, mapper);
    }

    // In non-PRIMARY contexts (Topology A, relay), `MembershipService` is
    // resolved from the `inMemoryMembershipService` bean itself
    // (InMemoryMembershipService implements MembershipService). No separate
    // fallback @Bean is needed — declaring one would register the same
    // instance under two names and trip Spring's "expected single matching
    // bean but found 2" when other beans inject `InMemoryMembershipService`
    // by type.

    /// Creates the per-record membership dispatcher. Registered on relay
    /// processes (`market.admin.broadcast.mode=TAILER`) and wired into
    /// `ConfigBroadcastTailer`'s extra-handlers list so membership records
    /// arrive on the same poll loop + channel that the config tailer is
    /// already draining. One daemon thread per process, one
    /// `AdminBroadcastChannel` poll cursor — avoids Chronicle Queue
    /// `StoreTailer` contention.
    ///
    /// Returned as `Consumer<AdminBroadcastFrame.Decoded>` to match the
    /// handler signature `ConfigBroadcastTailer` consumes.
    ///
    /// @param inner   the in-memory overlay to populate
    /// @param mapper  Jackson mapper
    /// @return the membership dispatcher
    @Bean
    @ConditionalOnExpression(
            "'${market.admin.broadcast.mode:}'.equals('TAILER')")
    public Consumer<AdminBroadcastFrame.Decoded> membershipBroadcastDispatcher(
            final InMemoryMembershipService inner,
            final ObjectMapper mapper) {
        return new MembershipBroadcastTailer(inner, mapper);
    }

    /// Creates the YAML-seed bootstrap bean. At context refresh it:
    ///
    /// 1. Registers the `SessionRegistry` as a listener on membership session
    ///    events so runtime `addSession` / `updateSession` / `removeSession`
    ///    calls (and the initial YAML seed below) mirror into the
    ///    session-layer registry.
    /// 2. Seeds `market.firms[]` into the overlay.
    /// 3. Seeds `market.firms[].sessions[]` into the overlay — the listener
    ///    forwards each to `SessionRegistry.register(...)`.
    ///
    /// Seeds bypass the broadcast channel — they're local config, not runtime
    /// mutations. Relay processes still receive runtime mutations through
    /// their tailer.
    ///
    /// @param overlay         the in-memory overlay to seed
    /// @param sessionRegistry the session-layer registry to keep in sync
    /// @param marketAcceptor  acceptor used to force-logout active sessions on
    ///                        removal; null in relay processes
    /// @param firms           firm catalog properties (source of `market.firms[]`)
    /// @param sessions        session policy properties (acceptor CompID)
    /// @return the bootstrap runner
    @Bean
    public MembershipBootstrap membershipBootstrap(
            final InMemoryMembershipService overlay,
            final @Autowired(required = false)
                    SessionRegistry sessionRegistry,
            final @Autowired(required = false)
                    ArtioMarketAcceptor marketAcceptor,
            final FirmsProperties firms,
            final SessionsProperties sessions) {
        return new MembershipBootstrap(overlay, sessionRegistry, marketAcceptor, firms, sessions);
    }

    /// Reads `market.firms[]` from `FirmsProperties`, seeds firms + their
    /// sessions into `InMemoryMembershipService`, and bridges
    /// `MembershipService` session events into the session-layer
    /// `SessionRegistry`. Runs on both primary and relay.
    public static final class MembershipBootstrap {

        private final InMemoryMembershipService overlay;
        private final @Nullable SessionRegistry sessionRegistry;
        private final @Nullable ArtioMarketAcceptor marketAcceptor;
        private final FirmsProperties firms;
        private final SessionsProperties sessions;

        /// Creates the bootstrap runner.
        ///
        /// @param overlayArg         the service to seed
        /// @param sessionRegistryArg session-layer registry to bridge into;
        ///                        optional (null on relay processes that don't run a FIX acceptor)
        /// @param marketAcceptorArg  acceptor used to force-logout active sessions on removal;
        ///                        optional (null on relay processes)
        /// @param firmsArg           firm catalog properties
        /// @param sessionsArg        session policy properties
        public MembershipBootstrap(final InMemoryMembershipService overlayArg,
                                   final @Nullable SessionRegistry sessionRegistryArg,
                                   final @Nullable ArtioMarketAcceptor marketAcceptorArg,
                                   final FirmsProperties firmsArg,
                                   final SessionsProperties sessionsArg) {
            this.overlay = overlayArg;
            this.sessionRegistry = sessionRegistryArg;
            this.marketAcceptor = marketAcceptorArg;
            this.firms = firmsArg;
            this.sessions = sessionsArg;
        }

        /// Called by Spring after construction; wires the listener bridge
        /// and seeds the overlay.
        @PostConstruct
        public void seed() {
            // 1. Bridge membership session events into SessionRegistry
            //    (skipped on relay processes that don't run a FIX acceptor).
            bridgeSessionEvents();
            // 2. Seed firms + sessions from YAML (events flow through the listener above).
            if (firms.firms() == null) {
                return;
            }
            String acceptorCompId = resolveAcceptorCompId(sessions);
            int nextAutoId = 1;
            for (final FirmsProperties.Firm y : firms.firms()) {
                if (y == null || y.name() == null) {
                    continue;
                }
                int firmId = y.id() != null ? y.id() : nextAutoId;
                nextAutoId = Math.max(nextAutoId, firmId + 1);
                if (overlay.findFirm(firmId).isEmpty()) {
                    overlay.applyFirmCreated(
                            new Firm(firmId, y.name(), y.smpEnabled(), false, 0L, 0L),
                            Principal.SYSTEM);
                }
                seedSessions(firmId, y.sessions(), acceptorCompId);
            }
        }

        private void bridgeSessionEvents() {
            if (sessionRegistry != null) {
                overlay.onSessionAdded((session, by) ->
                        sessionRegistry.register(toSessionInfo(session)));
                overlay.onSessionUpdated((previous, current, by) ->
                        sessionRegistry.register(toSessionInfo(current)));
            }
            // Force-logout any active FIX client and unregister from the session-layer
            // registry when a session is removed. Both guards are checked independently
            // so that relay processes (sessionRegistry==null, marketAcceptor==null) are
            // handled correctly — the listener body is a no-op in that case.
            overlay.onSessionRemoved((session, by, reason) -> onSessionRemoved(session, by));
        }

        private void onSessionRemoved(final Session session, final Principal by) {
            if (marketAcceptor != null) {
                marketAcceptor.disconnectSession(
                        session.senderCompId(), session.targetCompId(),
                        "Session removed by " + by.name());
            }
            if (sessionRegistry != null) {
                sessionRegistry.unregister(session.senderCompId(), session.targetCompId());
            }
        }

        private void seedSessions(final int firmId, final @Nullable List<SessionsProperties.SessionConfig> configs,
                                  final String acceptorCompId) {
            if (configs == null) {
                return;
            }
            for (final SessionsProperties.SessionConfig sc : configs) {
                if (sc == null || sc.targetCompId() == null) {
                    continue;
                }
                String senderCompId = sc.senderCompId() != null
                        ? sc.senderCompId() : acceptorCompId;
                Optional<Session> seeded = overlay.findSession(senderCompId, sc.targetCompId());
                if (seeded.isPresent()) {
                    // T-0439: the first seeding wins; a FIXP one met with another protocol refuses start-up.
                    FirmConfigLoader.refuseProtocolConflict(seeded.get(), sc.protocolOrDefault(),
                            "market.firms[].sessions[]");
                    continue;
                }
                Session session = new Session(
                        sc.targetCompId(), senderCompId, firmId,
                        resolveSessionType(sc),
                        Set.of(),  // allowed instruments — YAML "*" = all
                        sc.cancelOnDisconnect(),
                        false, 0L, 0L, sc.rfqRoleOrDefault(), sc.rfqCancelOnDisconnectOrDefault(),
                        sc.protocolOrDefault(), sc.gatewayOrDefault()); // T-0522
                overlay.applySessionAdded(session, Principal.SYSTEM);
            }
        }

        /// Converts a membership `Session` entity into a session-layer
        /// `SessionRegistry.SessionInfo` for the bridge. Session types
        /// convert by enum name — both enums declare the same four constants.
        private static SessionRegistry.SessionInfo toSessionInfo(final Session session) {
            return new SessionRegistry.SessionInfo(
                    session.senderCompId(),
                    session.targetCompId(),
                    session.firmId(),
                    SessionRegistry.SessionType.valueOf(session.sessionType().name()),
                    session.allowedInstrumentIds(),
                    session.cancelOnDisconnect(),
                    session.rfqRole(),
                    session.rfqCancelOnDisconnect(),
                    session.protocol(),
                    session.gateway()); // T-0522
        }

        private static SessionType resolveSessionType(final SessionsProperties.SessionConfig session) {
            // Null `session-type` defaults to ORDER_ENTRY (the common
            // case). MARKET_DATA / DROP_COPY / RFQ must be set
            // explicitly — the legacy "starts-with MD ⇒ MARKET_DATA"
            // heuristic was removed because a non-MD session sharing
            // the prefix would mis-route silently.
            if (session.sessionType() == null) {
                return SessionType.ORDER_ENTRY;
            }
            return switch (session.sessionType().toUpperCase(Locale.ROOT)) {
                case "DROP_COPY"   -> SessionType.DROP_COPY;
                case "MARKET_DATA" -> SessionType.MARKET_DATA;
                case "RFQ"         -> SessionType.RFQ;
                default            -> SessionType.ORDER_ENTRY;
            };
        }

        private static String resolveAcceptorCompId(final SessionsProperties sessions) {
            if (sessions.acceptorCompId() != null) {
                return sessions.acceptorCompId();
            }
            return "MARKET";
        }
    }
}
