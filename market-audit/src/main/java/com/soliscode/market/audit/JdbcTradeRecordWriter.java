package com.soliscode.market.audit;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

import javax.sql.DataSource;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.PriceScale;

/// Writes trade records to `market_trade_records` via JDBC.
///
/// Used in Topology B/C. The key method is
/// `.writeInTransaction(Connection, TradeRecord, int, long)`, which uses the
/// caller's open connection to insert the record once per shard and event-log position: a
/// replay of the same event inserts nothing. The SQL runs on H2 and PostgreSQL (T-0296).
///
/// Thread safety: called from the `audit-consumer` thread only. No
/// synchronisation required.
public class JdbcTradeRecordWriter implements TradeRecordWriterImpl {

    private static final Logger log = LoggerFactory.getLogger(JdbcTradeRecordWriter.class);

    /// A record with no shard and sequence (the non-transactional path): its shard_id and seq_no
    /// are NULL, which the unique constraint never matches.
    private static final String INSERT_SQL =
        "INSERT INTO market_trade_records " +
        "(order_id, instrument_id, side, fill_price, fill_qty, cum_qty, leaves_qty, timestamp_nanos) " +
        "VALUES (?, ?, ?, ?, ?, ?, ?, ?)";

    /// T-0296: a record is inserted unless its (shard, sequence) is already recorded, checked by
    /// [#EXISTS_SQL] first. Portable, unlike `ON CONFLICT … DO NOTHING`, which H2 does not accept
    /// with a column list; the writer runs on one thread, so the check and the insert do not race.
    private static final String EXISTS_SQL =
        "SELECT 1 FROM market_trade_records WHERE shard_id = ? AND seq_no = ?";

    private static final String INSERT_WITH_SHARD_SQL =
        "INSERT INTO market_trade_records " +
        "(shard_id, seq_no, order_id, instrument_id, side," +
        " fill_price, fill_qty, cum_qty, leaves_qty, timestamp_nanos) " +
        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    private final @Nullable DataSource dataSource;

    /// Creates a JDBC-backed trade record writer.
    ///
    /// @param dataSourceArg connection pool for the non-transactional
    ///        [#write] fallback; `null` when no `DataSource` bean exists (the
    ///        transactional path uses the caller's connection and never needs it)
    public JdbcTradeRecordWriter(final @Nullable DataSource dataSourceArg) {
        this.dataSource = dataSourceArg;
    }

    @Override
    public void write(final TradeRecord record) {
        // Non-transactional fallback — not used in the normal Topology B/C path.
        // Obtains its own connection and commits immediately.
        if (dataSource == null) {
            log.error("Failed to write trade record: no DataSource configured");
            return;
        }
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(INSERT_SQL)) {
            bindRecord(ps, record, 1);
            ps.executeUpdate();
        } catch (SQLException e) {
            log.error("Failed to write trade record: {}", e.getMessage());
        }
    }

    @Override
    public void writeInTransaction(final Connection conn, final TradeRecord record)
            throws SQLException {
        // Uses the caller's connection — called from within the open transaction
        // in AuditEventConsumer.processEventTransactionally.
        try (PreparedStatement ps = conn.prepareStatement(INSERT_SQL)) {
            bindRecord(ps, record, 1);
            ps.executeUpdate();
        }
    }

    /// Writes a trade record with shard + sequence number for idempotent replay.
    /// Called during Topology B/C transactional processing.
    ///
    /// @param conn open JDBC connection with `autoCommit=false`
    /// @param record trade record to persist
    /// @param shardId shard that produced this event
    /// @param seqNo sequence number within the shard
    /// @throws SQLException on JDBC error
    @Override
    public void writeInTransaction(final Connection conn, final TradeRecord record, final int shardId, final long seqNo)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(EXISTS_SQL)) {
            ps.setInt(1, shardId);
            ps.setLong(2, seqNo);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return;
                }
            }
        }
        try (PreparedStatement ps = conn.prepareStatement(INSERT_WITH_SHARD_SQL)) {
            ps.setInt(1, shardId);
            ps.setLong(2, seqNo);
            bindRecord(ps, record, 3);
            ps.executeUpdate();
        }
    }

    private int bindRecord(final PreparedStatement ps, final TradeRecord record,
                           final int startCol) throws SQLException {
        int col = startCol;
        ps.setLong(col++, record.orderId());
        ps.setInt(col++, record.instrumentId());
        ps.setInt(col++, record.side());
        // T-0290 (ADR 046): fill_price is DECIMAL(19, 9), the price exactly.
        ps.setBigDecimal(col++, PriceScale.toBigDecimal(record.fillPrice()));
        ps.setLong(col++, record.fillQuantity());
        ps.setLong(col++, record.cumulativeQuantity());
        ps.setLong(col++, record.leavesQuantity());
        ps.setLong(col++, record.timestampNanos());
        return col;
    }

    @Override
    public void flush() { /* no-op: JDBC commits are per-transaction */ }

    @Override
    public void close() { /* no-op: DataSource manages connection lifecycle */ }
}
