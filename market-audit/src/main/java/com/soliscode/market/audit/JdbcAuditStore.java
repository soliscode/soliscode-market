package com.soliscode.market.audit;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.List;

import javax.sql.DataSource;

import com.soliscode.market.api.PriceScale;

/// T-0307 (ADR 049): audit trade records in the table `market_trade_records`, each keyed by its
/// source and position (`shard_id`, `seq_no`) and written once, with each durable source's position
/// in `audit_watermarks` in the same transaction: a restart resumes after the position, and a replay
/// writes nothing twice. Runs on H2 and PostgreSQL (T-0296).
public final class JdbcAuditStore implements AuditStore {

    private static final String EXISTS_SQL = "SELECT 1 FROM market_trade_records WHERE shard_id = ? AND seq_no = ?";
    private static final String INSERT_SQL = "INSERT INTO market_trade_records "
            + "(shard_id, seq_no, mechanism, exec_type, trade_id, ref_trade_id, order_id, account_id, instrument_id,"
            + " side, fill_price, fill_qty, cum_qty, leaves_qty, transact_time_ms, trade_date, timestamp_nanos) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
    private static final String POSITION_SQL = "SELECT position FROM audit_watermarks WHERE shard_id = ?";
    private static final String UPDATE_POSITION_SQL =
            "UPDATE audit_watermarks SET position = ?, updated_at = CURRENT_TIMESTAMP WHERE shard_id = ?";
    private static final String INSERT_POSITION_SQL =
            "INSERT INTO audit_watermarks (shard_id, position, updated_at) VALUES (?, ?, CURRENT_TIMESTAMP)";

    private final DataSource dataSource;

    /// Creates the store.
    ///
    /// @param dataSourceArg the venue's database
    public JdbcAuditStore(final DataSource dataSourceArg) {
        this.dataSource = dataSourceArg;
    }

    @Override
    public long position(final int source) {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(POSITION_SQL)) {
            ps.setInt(1, source);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : -1L;
            }
        } catch (SQLException e) {
            throw new AuditWriteException("Failed to read the audit position of source " + source, e);
        }
    }

    @Override
    public void write(final List<TradeRecord> records, final int source, final long position) {
        try (Connection conn = dataSource.getConnection()) {
            boolean autoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                for (TradeRecord record : records) {
                    insert(conn, record);
                }
                if (source >= 0) {
                    keepPosition(conn, source, position);
                }
                conn.commit();
            } catch (SQLException | RuntimeException e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(autoCommit);
            }
        } catch (SQLException e) {
            throw new AuditWriteException("Failed to write " + records.size() + " audit trade record(s)", e);
        }
    }

    private static void insert(final Connection conn, final TradeRecord record) throws SQLException {
        // A record read from a queue on disk has a position, and is written once; a fed one (position 0)
        // is not keyed.
        boolean keyed = record.position() != 0L;
        if (keyed) {
            try (PreparedStatement ps = conn.prepareStatement(EXISTS_SQL)) {
                ps.setInt(1, record.source());
                ps.setLong(2, record.position());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return;
                    }
                }
            }
        }
        try (PreparedStatement ps = conn.prepareStatement(INSERT_SQL)) {
            int col = 1;
            if (keyed) {
                ps.setInt(col++, record.source());
                ps.setLong(col++, record.position());
            } else {
                ps.setNull(col++, Types.INTEGER);
                ps.setNull(col++, Types.BIGINT);
            }
            ps.setString(col++, record.mechanismName());
            ps.setInt(col++, record.execType());
            ps.setLong(col++, record.tradeId());
            ps.setLong(col++, record.refTradeId());
            ps.setLong(col++, record.orderId());
            ps.setInt(col++, record.accountId());
            ps.setInt(col++, record.instrumentId());
            ps.setInt(col++, record.side());
            ps.setBigDecimal(col++, PriceScale.toBigDecimal(record.price()));
            ps.setLong(col++, record.quantity());
            ps.setLong(col++, record.cumulativeQuantity());
            ps.setLong(col++, record.leavesQuantity());
            ps.setLong(col++, record.transactTimeMs());
            ps.setInt(col++, record.tradeDate());
            ps.setLong(col, record.transactTimeMs() * 1_000_000L);
            ps.executeUpdate();
        }
    }

    private static void keepPosition(final Connection conn, final int source, final long position)
            throws SQLException {
        int updated;
        try (PreparedStatement ps = conn.prepareStatement(UPDATE_POSITION_SQL)) {
            ps.setLong(1, position);
            ps.setInt(2, source);
            updated = ps.executeUpdate();
        }
        if (updated == 0) {
            try (PreparedStatement ps = conn.prepareStatement(INSERT_POSITION_SQL)) {
                ps.setInt(1, source);
                ps.setLong(2, position);
                ps.executeUpdate();
            }
        }
    }

    @Override
    public void close() {
        // The DataSource is the venue's.
    }
}
