package com.soliscode.market.audit;

/// Per-shard value holder for the round-robin loop in AuditEventConsumer.
///
/// `consecutiveCorrupt` is an `int[]` of length 1 rather
/// than a plain `int` to allow mutation inside the record context
/// without replacing the record reference.
///
/// Thread safety: all fields read/written by the `audit-consumer`
/// thread only. The tailer is not thread-safe and must not be shared
/// across threads.
///
/// In Topology A there are no shard tailers; this record is only used
/// in Topology B/C. The `tailer` field holds an opaque Object
/// reference to avoid a compile-time dependency on Chronicle Queue in this
/// module — market-app casts it to ExcerptTailer when constructing the
/// AuditEventConsumer.
///
/// @param shardId zero-based shard index
/// @param tailer `ExcerptTailer` at runtime (opaque to avoid compile dep)
/// @param watermark JDBC-backed watermark for this shard
/// @param consecutiveCorrupt single-element mutable counter for corrupt frames
@SuppressWarnings("ArrayRecordComponent") // consecutiveCorrupt is a single-element mutable counter
public record ShardTailerState(
    int shardId,
    Object tailer,
    JdbcAuditEventLogWatermark watermark,
    int[] consecutiveCorrupt
) {}
