package com.soliscode.market.session;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayDeque;
import java.util.Deque;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// Unit tests for [JdbcReferencePriceStore] (T-0164). The JDBC surface is
/// mocked (no embedded DB on this module's test classpath); the store's
/// real behaviour — cache seeding, upsert parameter binding, exception
/// swallowing, and the persist() no-op — is verified.
@Tag("unit")
class JdbcReferencePriceStoreTest {

    private DataSource dataSource;
    private Connection connection;

    @BeforeEach
    void setUp() {
        dataSource = mock(DataSource.class);
        connection = mock(Connection.class);
    }

    private record PriceRow(int instrumentId, long clob, long rfq) {}

    private ResultSet priceResultSet(final Iterable<PriceRow> rows) throws SQLException {
        ResultSet rs = mock(ResultSet.class);
        Deque<PriceRow> queue = new ArrayDeque<>();
        rows.forEach(queue::add);
        Cursor cursor = new Cursor();
        when(rs.next()).thenAnswer(inv -> {
            cursor.current = queue.poll();
            return cursor.current != null;
        });
        when(rs.getInt("instrument_id")).thenAnswer(inv -> cursor.current.instrumentId());
        when(rs.getLong("clob_last_px")).thenAnswer(inv -> cursor.current.clob());
        when(rs.getLong("rfq_last_px")).thenAnswer(inv -> cursor.current.rfq());
        return rs;
    }

    private static final class Cursor {
        private PriceRow current;
    }

    @Test
    void loadInto_seedsCacheFromRows() throws SQLException {
        Statement stmt = mock(Statement.class);
        ResultSet rs = priceResultSet(java.util.List.of(
                new PriceRow(1, 10_000L, 0L),
                new PriceRow(2, 0L, 20_000L)));
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.createStatement()).thenReturn(stmt);
        when(stmt.executeQuery(anyString())).thenReturn(rs);

        var store = new JdbcReferencePriceStore(dataSource);
        var cache = new LastTradePriceCache(16);
        store.loadInto(cache);

        assertThat(cache.size()).isEqualTo(2);
        assertThat(cache.get(1).clobLastPx()).isEqualTo(10_000L);
        assertThat(cache.get(1).rfqLastPx()).isZero();
        assertThat(cache.get(2).rfqLastPx()).isEqualTo(20_000L);
    }

    @Test
    void loadInto_swallowsSqlException_noThrow() throws SQLException {
        when(dataSource.getConnection()).thenThrow(new SQLException("connection refused"));

        var store = new JdbcReferencePriceStore(dataSource);
        var cache = new LastTradePriceCache(16);

        assertThatCode(() -> store.loadInto(cache)).doesNotThrowAnyException();
        assertThat(cache.size()).isZero();
    }

    @Test
    void persistEntry_bindsParametersAndExecutesUpsert() throws SQLException {
        PreparedStatement ps = mock(PreparedStatement.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(anyString())).thenReturn(ps);

        var store = new JdbcReferencePriceStore(dataSource);
        store.persistEntry(42, 11_000L, 22_000L, 1);

        verify(ps).setInt(1, 42);
        verify(ps).setLong(2, 11_000L);
        verify(ps).setLong(3, 22_000L);
        verify(ps).setInt(4, 1);
        // Parameter 5 is System.currentTimeMillis() — match on the index only.
        verify(ps).setLong(org.mockito.ArgumentMatchers.eq(5),
                org.mockito.ArgumentMatchers.anyLong());
        verify(ps).executeUpdate();
    }

    @Test
    void persistEntry_swallowsSqlException_noThrow() throws SQLException {
        // Closed/garbage data source: getConnection throws.
        when(dataSource.getConnection()).thenThrow(new SQLException("db down"));

        var store = new JdbcReferencePriceStore(dataSource);

        assertThatCode(() -> store.persistEntry(1, 1L, 1L, 0)).doesNotThrowAnyException();
    }

    @Test
    void persist_isLoggedNoOp_doesNotTouchDataSource() throws SQLException {
        var store = new JdbcReferencePriceStore(dataSource);
        var cache = new LastTradePriceCache(16);

        assertThatCode(() -> store.persist(cache)).doesNotThrowAnyException();

        // No-op: never opens a connection.
        verify(dataSource, times(0)).getConnection();
    }
}
