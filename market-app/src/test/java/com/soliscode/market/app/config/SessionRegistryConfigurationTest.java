/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.sql.SQLException;
import java.util.List;

import javax.sql.DataSource;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.refdata.InMemoryMembershipService;
import com.soliscode.market.session.SessionRegistry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// The firm and session loader ([SessionRegistryConfiguration#firmConfigLoader]): the YAML source
/// registers the infrastructure sessions of `market.sessions.list`, with their types; the JDBC
/// source loads from the database instead, and a database that cannot be reached stops the start.
@Tag("unit")
class SessionRegistryConfigurationTest {

    private final SessionRegistryConfiguration configuration = new SessionRegistryConfiguration();
    private final SessionRegistry registry = new SessionRegistry();

    @Test
    @DisplayName("the YAML source registers each listed session, typed, under the acceptor's CompID by default")
    void theYamlSourceRegistersEachListedSession() {
        SessionsProperties sessions = sessions("VENUE", List.of(
                session(null, "OE1", null),
                session("OTHER", "DC1", "drop_copy"),
                session(null, "MD1", "MARKET_DATA"),
                session(null, "OE2", "ORDER_ENTRY"),
                session(null, "RFQ1", "rfq"),
                session(null, "ODD", "SOMETHING_ELSE")));

        load(ConfigSourceProperties.Source.YAML, sessions, null);

        assertThat(type("VENUE", "OE1")).isEqualTo(SessionRegistry.SessionType.ORDER_ENTRY);
        assertThat(type("OTHER", "DC1")).isEqualTo(SessionRegistry.SessionType.DROP_COPY);
        assertThat(type("VENUE", "MD1")).isEqualTo(SessionRegistry.SessionType.MARKET_DATA);
        assertThat(type("VENUE", "OE2")).isEqualTo(SessionRegistry.SessionType.ORDER_ENTRY);
        assertThat(type("VENUE", "RFQ1")).isEqualTo(SessionRegistry.SessionType.RFQ);
        assertThat(type("VENUE", "ODD")).as("an unknown type is order entry").isEqualTo(
                SessionRegistry.SessionType.ORDER_ENTRY);
        assertThat(registry.firmId("VENUE", "OE1")).as("infrastructure sessions have no firm").isZero();
    }

    @Test
    @DisplayName("without an acceptor CompID the sessions are registered under MARKET")
    void withoutAnAcceptorCompIdTheSessionsAreUnderMarket() {
        load(ConfigSourceProperties.Source.YAML, sessions(null, List.of(session(null, "OE1", null))), null);
        assertThat(registry.get("MARKET", "OE1")).isNotNull();
    }

    @Test
    @DisplayName("the YAML source with no session list registers none")
    void noSessionListRegistersNone() {
        load(ConfigSourceProperties.Source.YAML, sessions("VENUE", null), null);
        assertThat(registry.size()).isZero();
    }

    @Test
    @DisplayName("the JDBC source does not register the YAML sessions, and with no data source loads nothing")
    void theJdbcSourceIgnoresTheYamlSessions() {
        load(ConfigSourceProperties.Source.JDBC, sessions("VENUE", List.of(session(null, "OE1", null))), null);
        assertThat(registry.size()).isZero();
    }

    @Test
    @DisplayName("a database that cannot be reached stops the start")
    void anUnreachableDatabaseStopsTheStart() throws SQLException {
        DataSource dataSource = mock(DataSource.class);
        SQLException cause = new SQLException("connection refused");
        when(dataSource.getConnection()).thenThrow(cause);

        assertThatThrownBy(() -> load(ConfigSourceProperties.Source.JDBC, sessions("VENUE", List.of()), dataSource))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Failed to load firm/session config from JDBC")
                .hasCause(cause);
    }

    private void load(final ConfigSourceProperties.Source source, final SessionsProperties sessions,
            final DataSource dataSource) {
        configuration.firmConfigLoader(new InMemoryMembershipService(), registry, source(source), sessions,
                dataSource);
    }

    private SessionRegistry.SessionType type(final String sender, final String target) {
        SessionRegistry.SessionInfo info = registry.get(sender, target);
        assertThat(info).as("%s->%s registered", sender, target).isNotNull();
        return info.sessionType();
    }

    private static ConfigSourceProperties source(final ConfigSourceProperties.Source source) {
        return new ConfigSourceProperties(source, new ConfigSourceProperties.DatasourceConfig(null, null, null));
    }

    private static SessionsProperties sessions(final String acceptorCompId,
            final List<SessionsProperties.SessionConfig> list) {
        return new SessionsProperties(null, null, null, 0, 0, 0, 0, acceptorCompId, list, null);
    }

    private static SessionsProperties.SessionConfig session(final String sender, final String target,
            final String type) {
        return new SessionsProperties.SessionConfig(sender, target, 30, false, null, type, null, null, null, null,
                null);
    }
}
