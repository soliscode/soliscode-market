/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Locale;
import java.util.Set;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import com.soliscode.market.refdata.InMemoryMembershipService;
import com.soliscode.market.session.FirmConfigLoader;
import com.soliscode.market.session.SessionRegistry;

/// Wires `SessionRegistry` and `FirmConfigLoader`.
/// Firm and account entities live in `InMemoryMembershipService`
/// (see `MembershipConfiguration`). Instrument entities live in
/// `InstrumentService` (see `InstrumentConfiguration`).
///
/// Populates registries from YAML or JDBC source at startup.
@Configuration
@Profile({"session-active", "drop-copy"})
public class SessionRegistryConfiguration {

    /// Creates session registry configuration.
    public SessionRegistryConfiguration() {}

    /// Creates the session registry.
    ///
    /// @return session registry
    @Bean
    public SessionRegistry sessionRegistry() {
        return new SessionRegistry();
    }

    /// Loads firm and session configuration from the configured source.
    /// Uses JDBC when `market.config.source=JDBC`; otherwise uses
    /// YAML-derived config. YAML-sourced firms are seeded into the
    /// `InMemoryMembershipService` by `MembershipConfiguration.MembershipBootstrap`;
    /// this bean only handles sessions from YAML + firms/sessions from JDBC.
    ///
    /// @param membershipService the membership service to seed with firms (JDBC path)
    /// @param sessionRegistry   session registry
    /// @param configSource      config-source properties (JDBC vs YAML)
    /// @param sessions          session policy properties (YAML sessions source)
    /// @param dataSource        application data source (optional)
    /// @return firm config loader
    @Bean
    public FirmConfigLoader firmConfigLoader(
            final InMemoryMembershipService membershipService,
            final SessionRegistry sessionRegistry,
            final ConfigSourceProperties configSource,
            final SessionsProperties sessions,
            final @Autowired(required = false)
            DataSource dataSource) {

        FirmConfigLoader loader = new FirmConfigLoader(membershipService, sessionRegistry);

        boolean useJdbc = configSource.source() == ConfigSourceProperties.Source.JDBC;

        if (useJdbc && dataSource != null) {
            try (Connection conn = dataSource.getConnection()) {
                loader.loadFromJdbc(conn);
            } catch (final SQLException e) {
                throw new IllegalStateException("Failed to load firm/session config from JDBC", e);
            }
        }

        // Firm-affiliated sessions (market.firms[].sessions[]) are seeded by
        // MembershipConfiguration.MembershipBootstrap — the bridge listener
        // then mirrors them into SessionRegistry. Only infrastructure sessions
        // (market.sessions.list[], firmId=0) are registered here since they
        // don't belong to any firm and thus have no MembershipService entity.
        if (!useJdbc
                && sessions.list() != null) {
            String acceptorCompId = resolveAcceptorCompId(sessions);
            for (final var session : sessions.list()) {
                String senderCompId = session.senderCompId() != null
                        ? session.senderCompId() : acceptorCompId;
                registerSession(sessionRegistry, senderCompId, session, 0);
            }
        }

        return loader;
    }

    /// Resolves the `SessionRegistry.SessionType` for a YAML session
    /// entry. Null `session-type` defaults to `ORDER_ENTRY` (the
    /// common case); MARKET_DATA / DROP_COPY / RFQ must be set
    /// explicitly. The legacy "starts-with MD ⇒ MARKET_DATA" prefix
    /// heuristic was removed because it could mis-route a non-MD
    /// session that happened to share the prefix.
    private static SessionRegistry.SessionType resolveSessionType(
            final SessionsProperties.SessionConfig session) {
        if (session.sessionType() == null) {
            return SessionRegistry.SessionType.ORDER_ENTRY;
        }
        return switch (session.sessionType().toUpperCase(Locale.ROOT)) {
            case "DROP_COPY"    -> SessionRegistry.SessionType.DROP_COPY;
            case "MARKET_DATA"  -> SessionRegistry.SessionType.MARKET_DATA;
            case "ORDER_ENTRY"  -> SessionRegistry.SessionType.ORDER_ENTRY;
            case "RFQ"          -> SessionRegistry.SessionType.RFQ;
            default             -> SessionRegistry.SessionType.ORDER_ENTRY;
        };
    }

    /// Resolves the shared acceptor CompID. Defaults to "MARKET" if not
    /// configured in `market.sessions.acceptor-comp-id`.
    private static String resolveAcceptorCompId(final SessionsProperties sessions) {
        if (sessions.acceptorCompId() != null) {
            return sessions.acceptorCompId();
        }
        return "MARKET";
    }

    /// Registers a single session in the `SessionRegistry`.
    private static void registerSession(
            final SessionRegistry registry,
            final String senderCompId,
            final SessionsProperties.SessionConfig session,
            final int firmId) {
        Set<Integer> allowedInstruments = Set.of();
        SessionRegistry.SessionType sessionType = resolveSessionType(session);
        registry.register(new SessionRegistry.SessionInfo(
                senderCompId,
                session.targetCompId(),
                firmId,
                sessionType,
                allowedInstruments,
                session.cancelOnDisconnect(),
                session.rfqRoleOrDefault(),
                session.rfqCancelOnDisconnectOrDefault(),
                session.protocolOrDefault(),
                session.gatewayOrDefault())); // T-0522
    }
}
