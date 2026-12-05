/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayDeque;
import java.util.Deque;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Session;
import com.soliscode.market.api.SessionType;
import com.soliscode.market.refdata.InMemoryMembershipService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// Unit tests for [FirmConfigLoader] (T-0164). JDBC rows are driven through
/// mocked `Statement`/`ResultSet` objects (no embedded DB on the
/// market-session test classpath); the loader's routing logic is verified
/// against a real `InMemoryMembershipService` and a real [SessionRegistry].
@Tag("unit")
class FirmConfigLoaderTest {

    private InMemoryMembershipService membership;
    private SessionRegistry sessionRegistry;
    private FirmConfigLoader loader;
    private Connection connection;
    /// T-0522: each row's stored gateway, by `<sender>/<target>` (absent: 0, read as 1).
    private final java.util.Map<String, Integer> gatewayOf = new java.util.HashMap<>();
    /// T-0522: the removed rows' gateways, by client CompID.
    private final java.util.Map<String, Integer> removedGateways = new java.util.LinkedHashMap<>();

    @BeforeEach
    void setUp() {
        membership = new InMemoryMembershipService();
        sessionRegistry = new SessionRegistry();
        // Mirror the production wiring: firm-affiliated sessions land in the
        // SessionRegistry via the MembershipService onSessionAdded listener.
        membership.onSessionAdded((session, by) ->
                sessionRegistry.register(new SessionRegistry.SessionInfo(
                        session.senderCompId(), session.targetCompId(), session.firmId(),
                        SessionRegistry.SessionType.valueOf(session.sessionType().name()),
                        session.allowedInstrumentIds(),
                        session.cancelOnDisconnect())));
        loader = new FirmConfigLoader(membership, sessionRegistry);
        connection = mock(Connection.class);
    }

    /// Row source for one firm.
    private record FirmRow(int firmId, String name, boolean smp) {}

    /// Row source for one participant.
    private record ParticipantRow(String sender, String target, int firmId,
                                  String sessionType, boolean cod) {}

    /// Wires the mocked connection so the firms query returns {@code firms}
    /// and the participants query returns {@code participants}.
    private void stub(final Iterable<FirmRow> firms, final Iterable<ParticipantRow> participants)
            throws SQLException {
        Statement firmStmt = mock(Statement.class);
        Statement removedStmt = mock(Statement.class);
        Statement partStmt = mock(Statement.class);
        // FirmConfigLoader calls createStatement() once per query: firms, removed rows (T-0522), participants.
        when(connection.createStatement()).thenReturn(firmStmt, removedStmt, partStmt);
        ResultSet removedRs = removedResultSet();
        when(removedStmt.executeQuery(anyString())).thenReturn(removedRs);

        ResultSet firmRs = firmResultSet(firms);
        ResultSet partRs = participantResultSet(participants);
        when(firmStmt.executeQuery(anyString())).thenReturn(firmRs);
        when(partStmt.executeQuery(anyString())).thenReturn(partRs);
    }

    private ResultSet firmResultSet(final Iterable<FirmRow> rows) throws SQLException {
        ResultSet rs = mock(ResultSet.class);
        Deque<FirmRow> queue = new ArrayDeque<>();
        rows.forEach(queue::add);
        FirmCursor cursor = new FirmCursor();
        when(rs.next()).thenAnswer(inv -> {
            cursor.current = queue.poll();
            return cursor.current != null;
        });
        when(rs.getInt("firm_id")).thenAnswer(inv -> cursor.current.firmId());
        when(rs.getString("name")).thenAnswer(inv -> cursor.current.name());
        when(rs.getBoolean("smp_enabled")).thenAnswer(inv -> cursor.current.smp());
        return rs;
    }

    private ResultSet participantResultSet(final Iterable<ParticipantRow> rows) throws SQLException {
        ResultSet rs = mock(ResultSet.class);
        Deque<ParticipantRow> queue = new ArrayDeque<>();
        rows.forEach(queue::add);
        ParticipantCursor cursor = new ParticipantCursor();
        when(rs.next()).thenAnswer(inv -> {
            cursor.current = queue.poll();
            return cursor.current != null;
        });
        when(rs.getString("sender_comp_id")).thenAnswer(inv -> cursor.current.sender());
        when(rs.getString("target_comp_id")).thenAnswer(inv -> cursor.current.target());
        when(rs.getInt("firm_id")).thenAnswer(inv -> cursor.current.firmId());
        when(rs.getString("session_type")).thenAnswer(inv -> cursor.current.sessionType());
        when(rs.getBoolean("cancel_on_disconnect")).thenAnswer(inv -> cursor.current.cod());
        // The column's default is 1 (V23).
        when(rs.getInt("gateway")).thenAnswer(inv -> gatewayOf.getOrDefault(
                cursor.current.sender() + "/" + cursor.current.target(), 1));
        return rs;
    }

    /// T-0522: the removed rows, `removedGateways`' client CompIDs and gateways.
    private ResultSet removedResultSet() throws SQLException {
        ResultSet rs = mock(ResultSet.class);
        Deque<java.util.Map.Entry<String, Integer>> queue = new ArrayDeque<>(removedGateways.entrySet());
        java.util.concurrent.atomic.AtomicReference<java.util.Map.Entry<String, Integer>> current =
                new java.util.concurrent.atomic.AtomicReference<>();
        when(rs.next()).thenAnswer(inv -> {
            current.set(queue.poll());
            return current.get() != null;
        });
        when(rs.getString("target_comp_id")).thenAnswer(inv -> current.get().getKey());
        when(rs.getInt("gateway")).thenAnswer(inv -> current.get().getValue());
        return rs;
    }

    private static final class FirmCursor {
        private FirmRow current;
    }

    private static final class ParticipantCursor {
        private ParticipantRow current;
    }

    @Test
    @DisplayName("T-0439: a session's protocol column reads FIX when empty, FIX or FIXP in any case; "
            + "anything else refuses start-up, naming the session")
    void protocolColumn() {
        assertThat(FirmConfigLoader.protocol(null, "C1")).isEqualTo(com.soliscode.market.api.SessionProtocol.FIX);
        assertThat(FirmConfigLoader.protocol(" ", "C1")).isEqualTo(com.soliscode.market.api.SessionProtocol.FIX);
        assertThat(FirmConfigLoader.protocol("fixp", "C1")).isEqualTo(com.soliscode.market.api.SessionProtocol.FIXP);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> FirmConfigLoader.protocol("SBE", "C1"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("session C1 has protocol 'SBE'");
    }

    @Test
    @DisplayName("T-0439: a session seeded first and declared again with another protocol, FIXP on either side, "
            + "refuses start-up; the same protocol, or FIX twice, does not")
    void protocolConflict() {
        com.soliscode.market.api.Session fixp = new com.soliscode.market.api.Session("BIN1", "MARKET", 1,
                com.soliscode.market.api.SessionType.ORDER_ENTRY, java.util.Set.of(), true, false, 0L, 0L,
                com.soliscode.market.api.RfqRole.BOTH, true,
                com.soliscode.market.api.SessionProtocol.FIXP);
        com.soliscode.market.api.Session fix = new com.soliscode.market.api.Session("FIX1", "MARKET", 1,
                com.soliscode.market.api.SessionType.ORDER_ENTRY, java.util.Set.of(), true, false, 0L, 0L,
                com.soliscode.market.api.RfqRole.BOTH, true,
                com.soliscode.market.api.SessionProtocol.FIX);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> FirmConfigLoader.refuseProtocolConflict(fixp,
                com.soliscode.market.api.SessionProtocol.FIX, "market_sessions"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("MARKET/BIN1 is declared FIXP and, in market_sessions, FIX");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> FirmConfigLoader.refuseProtocolConflict(fix,
                com.soliscode.market.api.SessionProtocol.FIXP, "market_sessions"))
                .isInstanceOf(IllegalStateException.class);
        FirmConfigLoader.refuseProtocolConflict(fixp, com.soliscode.market.api.SessionProtocol.FIXP, "x");
        FirmConfigLoader.refuseProtocolConflict(fix, com.soliscode.market.api.SessionProtocol.FIX, "x");
    }

    @Test
    @DisplayName("load firms seeds membership store")
    void loadFirmsSeedsMembershipStore() throws SQLException {
        stub(java.util.List.of(
                        new FirmRow(1, "Acme", true),
                        new FirmRow(2, "Globex", false)),
                java.util.List.of());

        loader.loadFromJdbc(connection);

        assertThat(membership.findFirm(1)).isPresent();
        assertThat(membership.findFirm(1).get().name()).isEqualTo("Acme");
        assertThat(membership.findFirm(1).get().smpEnabled()).isTrue();
        assertThat(membership.findFirm(2)).isPresent();
        assertThat(membership.findFirm(2).get().smpEnabled()).isFalse();
    }

    @Test
    @DisplayName("load firms skips existing firm first write wins")
    void loadFirmsSkipsExistingFirmFirstWriteWins() throws SQLException {
        // Pre-seed firm 1 with a different name; JDBC must not overwrite it.
        membership.applyFirmCreated(
                new com.soliscode.market.api.Firm(1, "Original", false, false, 0L, 0L),
                com.soliscode.market.api.Principal.SYSTEM);

        stub(java.util.List.of(new FirmRow(1, "FromJdbc", true)),
                java.util.List.of());

        loader.loadFromJdbc(connection);

        assertThat(membership.findFirm(1).get().name()).isEqualTo("Original");
        assertThat(membership.findFirm(1).get().smpEnabled()).isFalse();
    }

    @Test
    @DisplayName("firm affiliated session routes through membership")
    void firmAffiliatedSessionRoutesThroughMembership() throws SQLException {
        stub(java.util.List.of(),
                java.util.List.of(new ParticipantRow("MARKET", "CLIENT1", 7, "ORDER_ENTRY", true)));

        loader.loadFromJdbc(connection);

        assertThat(membership.findSession("MARKET", "CLIENT1")).isPresent();
        Session s = membership.findSession("MARKET", "CLIENT1").get();
        assertThat(s.firmId()).isEqualTo(7);
        assertThat(s.sessionType()).isEqualTo(SessionType.ORDER_ENTRY);
        // And, via the listener bridge, it reaches the SessionRegistry.
        assertThat(sessionRegistry.get("MARKET", "CLIENT1")).isNotNull();
    }

    @Test
    @DisplayName("infra session firm id zero registers directly in session registry")
    void infraSessionFirmIdZeroRegistersDirectlyInSessionRegistry() throws SQLException {
        stub(java.util.List.of(),
                java.util.List.of(new ParticipantRow("MARKET", "FEED1", 0, "MARKET_DATA", false)));

        loader.loadFromJdbc(connection);

        // firm_id=0 sessions bypass MembershipService (Session record requires firmId>0).
        assertThat(membership.findSession("MARKET", "FEED1")).isEmpty();
        SessionRegistry.SessionInfo info = sessionRegistry.get("MARKET", "FEED1");
        assertThat(info).isNotNull();
        assertThat(info.firmId()).isZero();
        assertThat(info.sessionType()).isEqualTo(SessionRegistry.SessionType.MARKET_DATA);
    }

    @Test
    @DisplayName("T-0522: a stored gateway is kept, infrastructure sessions included; one the venue lacks, or a "
            + "client CompID on two gateways, refuses the start")
    void aStoredGatewayIsCheckedAndKept() throws SQLException {
        membership.setGatewayCount(2);
        gatewayOf.put("MARKET/FEED2", 2);
        gatewayOf.put("MARKET/CLIENT2", 2);
        stub(java.util.List.of(), java.util.List.of(new ParticipantRow("MARKET", "FEED2", 0, "MARKET_DATA", false),
                new ParticipantRow("MARKET", "CLIENT2", 7, "ORDER_ENTRY", true)));
        loader.loadFromJdbc(connection);
        assertThat(sessionRegistry.get("MARKET", "FEED2").gateway()).as("an infrastructure session").isEqualTo(2);
        assertThat(membership.findSession("MARKET", "CLIENT2").get().gateway()).isEqualTo(2);

        gatewayOf.put("MARKET/CLIENT3", 3);
        stub(java.util.List.of(), java.util.List.of(new ParticipantRow("MARKET", "CLIENT3", 7, "ORDER_ENTRY", true)));
        assertThatThrownBy(() -> loader.loadFromJdbc(connection))
                .hasMessageContaining("names gateway 3; the venue has gateways 1 to 2");

        gatewayOf.put("OTHER/CLIENT2", 1);
        stub(java.util.List.of(), java.util.List.of(new ParticipantRow("OTHER", "CLIENT2", 7, "ORDER_ENTRY", true)));
        assertThatThrownBy(() -> loader.loadFromJdbc(connection)).as("against a session loaded before")
                .hasMessageContaining("client CompID CLIENT2 is on gateways 2 and 1");

        gatewayOf.put("A/TWICE", 1);
        gatewayOf.put("B/TWICE", 2);
        stub(java.util.List.of(), java.util.List.of(new ParticipantRow("A", "TWICE", 0, "MARKET_DATA", false),
                new ParticipantRow("B", "TWICE", 0, "MARKET_DATA", false)));
        assertThatThrownBy(() -> loader.loadFromJdbc(connection)).as("within the table")
                .hasMessageContaining("client CompID TWICE is on gateways 1 and 2");

        gatewayOf.put("MARKET/ZERO", 0);
        stub(java.util.List.of(), java.util.List.of(new ParticipantRow("MARKET", "ZERO", 7, "ORDER_ENTRY", true)));
        assertThatThrownBy(() -> loader.loadFromJdbc(connection)).as("a stored 0 is not read as 1")
                .hasMessageContaining("names gateway 0");

        removedGateways.put("GONE", 1); // removed on gateway 1, back under another acceptor on gateway 2
        gatewayOf.put("OTHER/GONE", 2);
        stub(java.util.List.of(), java.util.List.of(new ParticipantRow("OTHER", "GONE", 7, "ORDER_ENTRY", true)));
        assertThatThrownBy(() -> loader.loadFromJdbc(connection)).as("against a removed row")
                .hasMessageContaining("client CompID GONE is on gateways 1 and 2");
    }

    @Test
    @DisplayName("unknown session type throws illegal argument exception")
    void unknownSessionTypeThrowsIllegalArgumentException() throws SQLException {
        stub(java.util.List.of(),
                java.util.List.of(new ParticipantRow("MARKET", "FEED1", 0, "BOGUS", false)));

        assertThatThrownBy(() -> loader.loadFromJdbc(connection))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("a session's allowed instruments are read from their comma-separated list, blanks skipped")
    void allowedInstrumentsAreReadFromTheirList() {
        assertThat(FirmConfigLoader.instrumentIds(null)).isEmpty();
        assertThat(FirmConfigLoader.instrumentIds(" ")).isEmpty();
        assertThat(FirmConfigLoader.instrumentIds("3, 1,,7 ,")).containsExactlyInAnyOrder(1, 3, 7);
    }
}
