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
import java.util.HashMap;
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
    private Map<String, Integer> compIdToDealerId;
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
        compIdToDealerId = new HashMap<>();
        loader = new DealerListLoader(registry, compIdToDealerId);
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

        Map<Integer, int[]> map = loader.buildInstrumentDealerMap();
        assertThat(map.get(10)).hasSize(2);
        assertThat(map.get(20)).hasSize(1);
        // Distinct dealer IDs per CompID.
        assertThat(loader.buildAllDealers()).hasSize(2);
        assertThat(loader.compIdToDealerId()).containsKeys("DEALER_A", "DEALER_B");
        assertThat(loader.compIdToDealerId().get("DEALER_A"))
                .isNotEqualTo(loader.compIdToDealerId().get("DEALER_B"));
    }

    @Test
    @DisplayName("load from jdbc skips unknown comp id")
    void loadFromJdbcSkipsUnknownCompId() throws SQLException {
        stub(java.util.List.of(
                new DealerRow(10, "DEALER_A"),
                new DealerRow(10, "GHOST")));

        loader.loadFromJdbc(connection);

        // Only the resolvable dealer is registered.
        assertThat(loader.buildInstrumentDealerMap().get(10)).hasSize(1);
        assertThat(loader.compIdToDealerId()).containsOnlyKeys("DEALER_A");
    }

    @Test
    @DisplayName("comp id to dealer id is unmodifiable")
    void compIdToDealerIdIsUnmodifiable() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                loader.compIdToDealerId().put("X", 1))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    @DisplayName("add dealer same comp id across instruments reuses dealer id")
    void addDealerSameCompIdAcrossInstrumentsReusesDealerId() {
        loader.addDealer(1, "DEALER_A");
        loader.addDealer(2, "DEALER_A");

        int idForInstrument1 = loader.buildInstrumentDealerMap().get(1)[0];
        int idForInstrument2 = loader.buildInstrumentDealerMap().get(2)[0];
        assertThat(idForInstrument1).isEqualTo(idForInstrument2);
        // allDealers de-duplicates the shared id.
        assertThat(loader.buildAllDealers()).hasSize(1);
    }
}
