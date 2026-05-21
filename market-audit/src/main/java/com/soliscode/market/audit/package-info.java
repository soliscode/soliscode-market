/// Off-critical-path trade recording and audit log writing for the Electronic Market.
///
/// This module consumes matching-layer events via an in-memory queue (Topology A) or a
/// Chronicle Queue event log (Topology B/C). It writes fill records to a durable output
/// (flat file or PostgreSQL) and advances a watermark per shard so that no trade is lost
/// across process restarts. This module never blocks or slows the matching thread.
///
/// ## Key classes
///
///   - `AuditEventConsumer` - Single-threaded event loop. Drains events from the
///       event source, filters for fill events, writes trade records, and advances the
///       per-shard watermark. In Topology B/C, runs `AuditRecoveryCoordinator.runCatchUp`
///       synchronously before entering the multi-shard round-robin live-tail loop.
///   - `AuditEventLogWatermark` - Interface for reading and writing the durable watermark
///       position per matching shard. Implementations: `FileAuditEventLogWatermark` (Topology A)
///       and `JdbcAuditEventLogWatermark` (Topology B/C, written transactionally with
///       the trade record INSERT).
///   - `AuditRecoveryCoordinator` - Encapsulates startup catch-up logic for Topology B/C.
///       Reads each shard watermark and replays the Chronicle Queue from that position to the
///       current tail before entering live-tail mode.
///   - `TradeRecordWriter` - Interface for writing fill records for both counterparties
///       to a durable output. Implementations: `FileTradeRecordWriter` and
///       `JdbcTradeRecordWriter` (with idempotent INSERT ON CONFLICT DO NOTHING).
///   - `TradeRecord` - Immutable value record for a single trade side: orderId,
///       instrumentId, side, fillPrice, fillQuantity, cumulativeQuantity, leavesQuantity,
///       and nanosecond timestamp.
///   - `AuditMetrics` - Off-heap Agrona counter slot IDs for audit metrics including
///       corrupt-entry count, watermark gap count, and per-shard lag gauges.
///
///
/// ## Design constraints
///
///   - Annotation-free: no Spring, no framework annotations. All wiring is in `market-app`.
///   - Depends only on `market-api` at compile time.
///   - Off-critical-path only: no code in this module is invoked by the matching thread.
///   - No event production: audit reads events and never writes back to any inbound queue.
@NullMarked
package com.soliscode.market.audit;

import org.jspecify.annotations.NullMarked;

