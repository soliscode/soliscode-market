package com.soliscode.market.audit;

/// Durable watermark tracking the last event log position successfully
/// processed by the audit consumer for a given matching shard.
///
/// On startup, the audit consumer reads the watermark and resumes
/// tailing the event log from that position. After each batch commit
/// to the trade record, the watermark is advanced.
///
/// Thread safety: accessed from a single audit consumer thread only.
public interface AuditEventLogWatermark {

    /// Returns the last successfully committed event log position.
    ///
    /// Returns `-1` if no watermark has been persisted (first start).
    ///
    /// @return the last committed position, or -1
    long lastCommittedPosition();

    /// Advances the watermark to the given position.
    ///
    /// Called after a batch of trade records has been successfully
    /// written to durable storage. The position must be monotonically
    /// increasing — advancing to a position less than or equal to
    /// the current watermark is a programming error.
    ///
    /// @param position the new watermark position
    /// @throws IllegalArgumentException if position <= current watermark
    void advance(long position);

    /// Persists the current watermark to durable storage.
    ///
    /// Called during graceful shutdown to ensure the watermark
    /// reflects all processed events. Implementations backed by a JDBC
    /// transaction (JdbcAuditEventLogWatermark) may make this a no-op
    /// because persistence is handled atomically inside the trade record
    /// transaction.
    void flush();
}
