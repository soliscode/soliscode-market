package com.soliscode.market.audit;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

/// Internal interface for trade record writing used within market-audit.
///
/// Distinct from [com.soliscode.market.api.TradeRecordWriter] which has
/// a different signature (flat parameters vs TradeRecord value object). This
/// module-level interface operates on `TradeRecord` value objects and
/// supports transactional watermark co-location.
interface TradeRecordWriterImpl {

    /// Writes a single trade record.
    ///
    /// @param record the trade record to write; must not be null
    void write(TradeRecord record);

    /// Writes a trade record within an already-open JDBC connection/transaction.
    ///
    /// Default implementation delegates to `.write(TradeRecord)`,
    /// ignoring the connection. Implementations that require transactional
    /// watermark co-location (e.g. JdbcTradeRecordWriter) override this
    /// method to use the caller's connection.
    ///
    /// @param conn an open JDBC connection with autoCommit=false
    /// @param record the trade record to write; must not be null
    /// @throws SQLException on JDBC error
    default void writeInTransaction(final Connection conn, final TradeRecord record)
            throws SQLException {
        write(record);
    }

    /// Writes a trade record within an already-open transaction, identified by the shard that
    /// produced it and its position in that shard's event log, so that a replay writes it once
    /// (T-0296).
    ///
    /// Default implementation delegates to `.writeInTransaction(Connection, TradeRecord)`.
    ///
    /// @param conn    an open JDBC connection with autoCommit=false
    /// @param record  the trade record to write; must not be null
    /// @param shardId the shard that produced the event
    /// @param seqNo   the event's position in the shard's event log
    /// @throws SQLException on JDBC error
    default void writeInTransaction(final Connection conn, final TradeRecord record, final int shardId,
            final long seqNo) throws SQLException {
        writeInTransaction(conn, record);
    }

    /// Writes a batch of trade records atomically.
    ///
    /// Default implementation delegates to `.write(TradeRecord)`
    /// for each record.
    ///
    /// @param records the records to write; must not be null or empty
    default void writeBatch(final List<TradeRecord> records) {
        for (TradeRecord record : records) {
            write(record);
        }
    }

    /// Flushes any buffered output to durable storage.
    ///
    /// Called after each batch and during graceful shutdown.
    void flush();

    /// Closes the writer and releases resources.
    ///
    /// Flushes before closing. Idempotent.
    void close();
}
