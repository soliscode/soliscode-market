/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// Unit tests for [DealerListLoader] (T-0164): JDBC dealer-allowlist loading,
/// CompID resolution + per-instrument grouping, unknown-CompID skip, and the
/// derived map/array accessors. JDBC rows are driven through mocked
/// `PreparedStatement`/`ResultSet` against a real [SessionRegistry].
@Tag("unit")
class DealerListLoaderJdbcTest {

    private SessionRegistry registry;
    private DealerListLoader loader;
    private Connection connection;

    @BeforeEach
    void setUp() {
        registry = new SessionRegistry();
        // Register two known dealers (resolvable by TargetCompID).
        registry.register(new SessionRegistry.SessionInfo(
                "MARKET", "DEALER_A", 1, SessionRegistry.SessionType.RFQ, Set.of(), false));
        registry.register(new SessionRegistry.SessionInfo(
                "MARKET", "DEALER_B", 2, SessionRegistry.SessionType.RFQ, Set.of(), false));
        loader = new DealerListLoader(registry);
        connection = mock(Connection.class);
    }

    private record DealerRow(int instrumentId, String compId) {}

    private void stub(final Iterable<DealerRow> rows) throws SQLException {
        PreparedStatement ps = mock(PreparedStatement.class);
        ResultSet rs = mock(ResultSet.class);
        Deque<DealerRow> queue = new ArrayDeque<>();
        rows.forEach(queue::add);
        Cursor cursor = new Cursor();
        when(rs.next()).thenAnswer(inv -> {
            cursor.current = queue.poll();
            return cursor.current != null;
        });
        when(rs.getInt("instrument_id")).thenAnswer(inv -> cursor.current.instrumentId());
        when(rs.getString("dealer_comp_id")).thenAnswer(inv -> cursor.current.compId());
        when(ps.executeQuery()).thenReturn(rs);
        when(connection.prepareStatement(org.mockito.ArgumentMatchers.anyString())).thenReturn(ps);
    }

    private static final class Cursor {
        private DealerRow current;
    }

    @Test
    @DisplayName("load from jdbc resolves known dealers groups by instrument")
    void loadFromJdbcResolvesKnownDealersGroupsByInstrument() throws SQLException {
        stub(java.util.List.of(
                new DealerRow(10, "DEALER_A"),
                new DealerRow(10, "DEALER_B"),
                new DealerRow(20, "DEALER_A")));

        loader.loadFromJdbc(connection);

        Map<Integer, java.util.List<String>> map = loader.buildInstrumentDealerMap();
        assertThat(map.get(10)).containsExactly("DEALER_A", "DEALER_B");
        assertThat(map.get(20)).containsExactly("DEALER_A");
    }

    @Test
    @DisplayName("load from jdbc skips unknown comp id")
    void loadFromJdbcSkipsUnknownCompId() throws SQLException {
        stub(java.util.List.of(
                new DealerRow(10, "DEALER_A"),
                new DealerRow(10, "GHOST")));

        loader.loadFromJdbc(connection);

        // Only the resolvable dealer is registered.
        assertThat(loader.buildInstrumentDealerMap().get(10)).containsExactly("DEALER_A");
    }

    @Test
    @DisplayName("the lists built cannot be changed")
    void theListsBuiltAreUnmodifiable() {
        loader.addDealer(1, "DEALER_A");
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                loader.buildInstrumentDealerMap().get(1).add("X"))
                .isInstanceOf(UnsupportedOperationException.class);
    }
}
