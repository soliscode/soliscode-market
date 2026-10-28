package com.soliscode.market.audit;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// JDBC-backed watermark persistence for Topology B/C.
///
/// Stores the watermark position in the `audit_watermarks` PostgreSQL
/// table transactionally alongside the trade record INSERT. This guarantees
/// that a crash between the trade record write and the watermark update cannot
/// occur — both succeed or both roll back together (AC-AU-03).
///
/// On construction, reads the current watermark from the database. Returns
/// -1 if no row exists (new shard or first start — catch-up begins from
/// position 0).
///
/// Thread safety: accessed from the single `audit-consumer` thread
/// only. No synchronisation is required.
///
/// `.advance(long)` updates in-memory state only. The physical write
/// is performed by `.persistInTransaction(Connection)` which must be
/// called within the open JDBC connection used for the trade record INSERT.
/// `.flush()` is a no-op because the watermark is always written
/// transactionally.
public class JdbcAuditEventLogWatermark implements AuditEventLogWatermark {

    private static final Logger log = LoggerFactory.getLogger(JdbcAuditEventLogWatermark.class);

    private final DataSource dataSource;
    private final int shardId;
    private long currentPosition;

    /// Creates a JDBC-backed watermark for the given shard.
    ///
    /// @param dataSourceArg connection pool for watermark reads/writes
    /// @param shardIdArg zero-based shard index
    public JdbcAuditEventLogWatermark(final DataSource dataSourceArg, final int shardIdArg) {
        this.dataSource = dataSourceArg;
        this.shardId = shardIdArg;
        this.currentPosition = loadFromDb();
    }

    @Override
    public long lastCommittedPosition() {
        return currentPosition;
    }

    @Override
    public void advance(final long position) {
        if (position <= currentPosition) {
            throw new IllegalArgumentException(
                "Watermark must advance: current=" + currentPosition + ", requested=" + position);
        }
        currentPosition = position;
        // Physical write happens in persistInTransaction(conn) — called from within
        // the open JDBC transaction in AuditEventConsumer.processEventTransactionally.
    }

    /// Writes the watermark update into an already-open JDBC connection.
    ///
    /// Must be called from within an active JDBC transaction (autoCommit=false)
    /// by `AuditEventConsumer.processEventTransactionally`. The connection
    /// is owned and committed by the caller.
    ///
    /// @param conn an open JDBC connection with autoCommit=false
    /// @throws SQLException on JDBC error
    public void persistInTransaction(final Connection conn) throws SQLException {
        // T-0296: update, then insert if the shard has no row yet, which runs on H2 and PostgreSQL
        // (ON CONFLICT … DO UPDATE is PostgreSQL only). One consumer writes each shard's row.
        int updated;
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE audit_watermarks SET position = ?, updated_at = CURRENT_TIMESTAMP WHERE shard_id = ?")) {
            ps.setLong(1, currentPosition);
            ps.setInt(2, shardId);
            updated = ps.executeUpdate();
        }
        if (updated == 0) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO audit_watermarks (shard_id, position, updated_at) VALUES (?, ?, CURRENT_TIMESTAMP)")) {
                ps.setInt(1, shardId);
                ps.setLong(2, currentPosition);
                ps.executeUpdate();
            }
        }
    }

    /// No-op: watermark is written transactionally with the trade record.
    @Override
    public void flush() { /* no-op */ }

    private long loadFromDb() {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT position FROM audit_watermarks WHERE shard_id = ?")) {
            ps.setInt(1, shardId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getLong(1);
                }
            }
        } catch (SQLException e) {
            log.warn("Failed to load watermark from DB for shard {}: {}", shardId, e.getMessage());
        }
        return -1L;
    }
}
