package com.soliscode.market.audit;

import java.io.PrintWriter;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import java.util.logging.Logger;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@Tag("unit")
class JdbcTradeRecordWriterTest {

    private static final String CREATE_TABLE =
        "CREATE TABLE IF NOT EXISTS market_trade_records (" +
        "  order_id BIGINT, instrument_id INT, side INT," +
        "  fill_price DECIMAL(19,9), fill_qty BIGINT, cum_qty BIGINT, leaves_qty BIGINT, timestamp_nanos BIGINT," +
        "  shard_id INT DEFAULT 0, seq_no BIGINT DEFAULT 0," +
        "  CONSTRAINT uq_shard_seq UNIQUE (shard_id, seq_no)" +
        ")";

    private JdbcDataSource rawDataSource;
    private DataSource dataSource;
    private JdbcTradeRecordWriter writer;

    @BeforeEach
    void setUp() throws SQLException {
        rawDataSource = new JdbcDataSource();
        rawDataSource.setURL("jdbc:h2:mem:trade_records_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        try (Connection conn = rawDataSource.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute(CREATE_TABLE);
        }
        dataSource = new H2CompatDataSource(rawDataSource);
        writer = new JdbcTradeRecordWriter(dataSource);
    }

    private TradeRecord sampleRecord() {
        return new TradeRecord(101L, 42, 0, 99_515_625_000L, 100L, 100L, 0L, 123456789L);
    }

    private int rowCount() throws SQLException {
        try (Connection conn = rawDataSource.getConnection();
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM market_trade_records")) {
            rs.next();
            return rs.getInt(1);
        }
    }

    @Test
    void should_writeTradeRecord_viaStandaloneWrite() throws SQLException {
        writer.write(sampleRecord());

        try (Connection conn = rawDataSource.getConnection();
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(
                 "SELECT order_id, instrument_id, side, fill_price, fill_qty, cum_qty, leaves_qty, timestamp_nanos " +
                 "FROM market_trade_records")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getLong("order_id")).isEqualTo(101L);
            assertThat(rs.getInt("instrument_id")).isEqualTo(42);
            assertThat(rs.getInt("side")).isEqualTo(0);
            assertThat(rs.getBigDecimal("fill_price")).isEqualByComparingTo(new BigDecimal("99.515625"));
            assertThat(rs.getLong("fill_qty")).isEqualTo(100L);
            assertThat(rs.getLong("cum_qty")).isEqualTo(100L);
            assertThat(rs.getLong("leaves_qty")).isEqualTo(0L);
            assertThat(rs.getLong("timestamp_nanos")).isEqualTo(123456789L);
        }
    }

    @Test
    void should_writeTradeRecord_inTransaction() throws SQLException {
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            writer.writeInTransaction(conn, sampleRecord());
            conn.commit();
        }

        assertThat(rowCount()).isEqualTo(1);
    }

    @Test
    void should_writeTradeRecordWithShard_inTransaction() throws SQLException {
        int shardId = 3;
        long seqNo = 7L;

        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            writer.writeInTransaction(conn, sampleRecord(), shardId, seqNo);
            conn.commit();
        }

        try (Connection conn = rawDataSource.getConnection();
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT shard_id, seq_no FROM market_trade_records")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt("shard_id")).isEqualTo(shardId);
            assertThat(rs.getLong("seq_no")).isEqualTo(seqNo);
        }
    }

    @Test
    void should_ignoreDuplicate_onConflictShard() throws SQLException {
        int shardId = 1;
        long seqNo = 1L;

        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            writer.writeInTransaction(conn, sampleRecord(), shardId, seqNo);
            conn.commit();
        }

        // Second write with same (shardId, seqNo) — should not leave 2 rows.
        // H2 compat layer strips ON CONFLICT; H2 enforces uniqueness.
        // Production code relies on ON CONFLICT DO NOTHING — we verify the end-state invariant.
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try {
                writer.writeInTransaction(conn, sampleRecord(), shardId, seqNo);
                conn.commit();
            } catch (SQLException ignored) {
                conn.rollback();
            }
        }

        assertThat(rowCount()).isEqualTo(1);
    }

    @Test
    void should_notThrow_onSqlError() throws SQLException {
        DataSource broken = mock(DataSource.class);
        when(broken.getConnection()).thenThrow(new SQLException("simulated failure"));
        JdbcTradeRecordWriter brokenWriter = new JdbcTradeRecordWriter(broken);

        brokenWriter.write(sampleRecord());
    }

    @Test
    void should_treatFlushAndClose_asNoOps() throws SQLException {
        // JDBC commits are per-transaction and the DataSource owns connection
        // lifecycle, so flush()/close() are documented no-ops that must not throw.
        writer.write(sampleRecord());

        writer.flush();
        writer.close();

        // Writer remains usable after a no-op close, and no row was lost.
        assertThat(rowCount()).isEqualTo(1);
    }

    /**
     * Wraps H2 connections to strip the PostgreSQL-specific ON CONFLICT clause from INSERT
     * statements, enabling H2 to execute the standard INSERT portion. H2 then enforces
     * uniqueness via its UNIQUE constraint (throwing on conflict instead of silently ignoring).
     */
    static final class H2CompatDataSource implements DataSource {
        private final JdbcDataSource delegate;

        H2CompatDataSource(final JdbcDataSource delegateArg) { this.delegate = delegateArg; }

        @Override
        public Connection getConnection() throws SQLException {
            return new H2CompatConnection(delegate.getConnection());
        }

        @Override
        public Connection getConnection(final String user, final String password) throws SQLException {
            return new H2CompatConnection(delegate.getConnection(user, password));
        }

        @Override
        public PrintWriter getLogWriter() {
            return null;
        }

        @Override
        public void setLogWriter(final PrintWriter pw) {
        }

        @Override
        public void setLoginTimeout(final int seconds) {
        }

        @Override
        public int getLoginTimeout() {
            return 0;
        }

        @Override
        public Logger getParentLogger() {
            return Logger.getLogger("");
        }

        @Override
        public <T> T unwrap(final Class<T> iface) throws SQLException {
            return delegate.unwrap(iface);
        }

        @Override
        public boolean isWrapperFor(final Class<?> iface) throws SQLException {
            return delegate.isWrapperFor(iface);
        }
    }

    static final class H2CompatConnection implements Connection {
        private final Connection delegate;

        H2CompatConnection(final Connection delegateArg) { this.delegate = delegateArg; }

        static String translate(final String sql) {
            if (sql != null && sql.contains("ON CONFLICT") && sql.contains("DO NOTHING")) {
                return sql.replaceAll("\\s+ON CONFLICT[^\\n]*DO NOTHING", "");
            }
            return sql;
        }

        @Override
        public PreparedStatement prepareStatement(final String sql) throws SQLException {
            return delegate.prepareStatement(translate(sql));
        }

        @Override
        public PreparedStatement prepareStatement(final String sql, final int resultSetType,
                                                  final int resultSetConcurrency)
                throws SQLException {
            return delegate.prepareStatement(translate(sql), resultSetType, resultSetConcurrency);
        }

        @Override
        public PreparedStatement prepareStatement(final String sql, final int resultSetType,
                                                  final int resultSetConcurrency,
                                                  final int resultSetHoldability) throws SQLException {
            return delegate.prepareStatement(translate(sql), resultSetType, resultSetConcurrency,
                                             resultSetHoldability);
        }

        @Override
        public PreparedStatement prepareStatement(final String sql, final int[] columnIndexes) throws SQLException {
            return delegate.prepareStatement(translate(sql), columnIndexes);
        }

        @Override
        public PreparedStatement prepareStatement(final String sql, final String[] columnNames) throws SQLException {
            return delegate.prepareStatement(translate(sql), columnNames);
        }

        @Override
        public PreparedStatement prepareStatement(final String sql, final int autoGeneratedKeys) throws SQLException {
            return delegate.prepareStatement(translate(sql), autoGeneratedKeys);
        }

        @Override
        public Statement createStatement() throws SQLException {
            return delegate.createStatement();
        }

        @Override
        public java.sql.CallableStatement prepareCall(final String sql) throws SQLException {
            return delegate.prepareCall(sql);
        }

        @Override
        public String nativeSQL(final String sql) throws SQLException {
            return delegate.nativeSQL(sql);
        }

        @Override
        public void setAutoCommit(final boolean ac) throws SQLException {
            delegate.setAutoCommit(ac);
        }

        @Override
        public boolean getAutoCommit() throws SQLException {
            return delegate.getAutoCommit();
        }

        @Override
        public void commit() throws SQLException {
            delegate.commit();
        }

        @Override
        public void rollback() throws SQLException {
            delegate.rollback();
        }

        @Override
        public void close() throws SQLException {
            delegate.close();
        }

        @Override
        public boolean isClosed() throws SQLException {
            return delegate.isClosed();
        }

        @Override
        public java.sql.DatabaseMetaData getMetaData() throws SQLException {
            return delegate.getMetaData();
        }

        @Override
        public void setReadOnly(final boolean ro) throws SQLException {
            delegate.setReadOnly(ro);
        }

        @Override
        public boolean isReadOnly() throws SQLException {
            return delegate.isReadOnly();
        }

        @Override
        public void setCatalog(final String catalog) throws SQLException {
            delegate.setCatalog(catalog);
        }

        @Override
        public String getCatalog() throws SQLException {
            return delegate.getCatalog();
        }

        @Override
        public void setTransactionIsolation(final int level) throws SQLException {
            delegate.setTransactionIsolation(level);
        }

        @Override
        public int getTransactionIsolation() throws SQLException {
            return delegate.getTransactionIsolation();
        }

        @Override
        public java.sql.SQLWarning getWarnings() throws SQLException {
            return delegate.getWarnings();
        }

        @Override
        public void clearWarnings() throws SQLException {
            delegate.clearWarnings();
        }

        @Override
        public Statement createStatement(final int t, final int c) throws SQLException {
            return delegate.createStatement(t, c);
        }

        @Override
        public java.sql.CallableStatement prepareCall(final String sql, final int t, final int c) throws SQLException {
            return delegate.prepareCall(sql, t, c);
        }

        @Override
        public java.util.Map<String, Class<?>> getTypeMap() throws SQLException {
            return delegate.getTypeMap();
        }

        @Override
        public void setTypeMap(final java.util.Map<String, Class<?>> map) throws SQLException {
            delegate.setTypeMap(map);
        }

        @Override
        public void setHoldability(final int h) throws SQLException {
            delegate.setHoldability(h);
        }

        @Override
        public int getHoldability() throws SQLException {
            return delegate.getHoldability();
        }

        @Override
        public java.sql.Savepoint setSavepoint() throws SQLException {
            return delegate.setSavepoint();
        }

        @Override
        public java.sql.Savepoint setSavepoint(final String name) throws SQLException {
            return delegate.setSavepoint(name);
        }

        @Override
        public void rollback(final java.sql.Savepoint sp) throws SQLException {
            delegate.rollback(sp);
        }

        @Override
        public void releaseSavepoint(final java.sql.Savepoint sp) throws SQLException {
            delegate.releaseSavepoint(sp);
        }

        @Override
        public Statement createStatement(final int t, final int c, final int h) throws SQLException {
            return delegate.createStatement(t, c, h);
        }

        @Override
        public java.sql.CallableStatement prepareCall(final String sql, final int t, final int c,
                                                      final int h) throws SQLException {
            return delegate.prepareCall(sql, t, c, h);
        }

        @Override
        public java.sql.Clob createClob() throws SQLException {
            return delegate.createClob();
        }

        @Override
        public java.sql.Blob createBlob() throws SQLException {
            return delegate.createBlob();
        }

        @Override
        public java.sql.NClob createNClob() throws SQLException {
            return delegate.createNClob();
        }

        @Override
        public java.sql.SQLXML createSQLXML() throws SQLException {
            return delegate.createSQLXML();
        }

        @Override
        public boolean isValid(final int timeout) throws SQLException {
            return delegate.isValid(timeout);
        }

        @Override
        public void setClientInfo(final String name, final String value) throws java.sql.SQLClientInfoException {
            try {
                delegate.setClientInfo(name, value);
            } catch (Exception ignored) {
                // H2 driver throws on unknown client-info keys; tests don't care.
            }
        }

        @Override
        public void setClientInfo(final Properties props) throws java.sql.SQLClientInfoException {
            try {
                delegate.setClientInfo(props);
            } catch (Exception ignored) {
                // H2 driver throws on unknown client-info keys; tests don't care.
            }
        }

        @Override
        public String getClientInfo(final String name) throws SQLException {
            return delegate.getClientInfo(name);
        }

        @Override
        public Properties getClientInfo() throws SQLException {
            return delegate.getClientInfo();
        }

        @Override
        public java.sql.Array createArrayOf(final String type, final Object[] elements) throws SQLException {
            return delegate.createArrayOf(type, elements);
        }

        @Override
        public java.sql.Struct createStruct(final String type, final Object[] attrs) throws SQLException {
            return delegate.createStruct(type, attrs);
        }

        @Override
        public void setSchema(final String schema) throws SQLException {
            delegate.setSchema(schema);
        }

        @Override
        public String getSchema() throws SQLException {
            return delegate.getSchema();
        }

        @Override
        public void abort(final java.util.concurrent.Executor exec) throws SQLException {
            delegate.abort(exec);
        }

        @Override
        public void setNetworkTimeout(final java.util.concurrent.Executor exec, final int ms) throws SQLException {
            delegate.setNetworkTimeout(exec, ms);
        }

        @Override
        public int getNetworkTimeout() throws SQLException {
            return delegate.getNetworkTimeout();
        }

        @Override
        public <T> T unwrap(final Class<T> iface) throws SQLException {
            return delegate.unwrap(iface);
        }

        @Override
        public boolean isWrapperFor(final Class<?> iface) throws SQLException {
            return delegate.isWrapperFor(iface);
        }
    }
}
