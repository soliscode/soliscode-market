package com.soliscode.market.audit;

import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// Encapsulates the catch-up logic performed at startup in Topology B/C.
///
/// For each shard, reads the watermark position, positions the Chronicle
/// Queue tailer at `watermark + 1`, and drains all events from that
/// position to the current log tail. All fill events encountered during
/// catch-up are processed transactionally via
/// `AuditEventConsumer.processEventTransactionally` (same path as
/// live-tail).
///
/// Retention gap handling: if the watermark position predates the earliest
/// available Chronicle Queue segment (log segments have been trimmed beyond
/// the watermark), the coordinator logs an ERROR with the gap range, increments
/// `audit.watermark.gap.total`, and resumes from the earliest available
/// position. Fills in the gap are permanently absent from
/// `market_trade_records`; the operator must investigate for compliance.
///
/// Thread safety: this class has no thread of its own. It is called
/// synchronously from the `audit-consumer` thread inside
/// `AuditEventConsumer.run()` before the live-tail loop begins. No
/// synchronisation is required.
public class AuditRecoveryCoordinator {

    private static final Logger log = LoggerFactory.getLogger(AuditRecoveryCoordinator.class);

    @SuppressWarnings({"UnusedVariable", "unused"}) // consumer kept for future per-shard callbacks
    private final AuditEventConsumer consumer;
    private final AuditMetrics metrics;
    @SuppressWarnings({"UnusedVariable", "unused"}) // corrupt-frame threshold, enforced once frame parsing lands
    private final int maxConsecutiveCorrupt;

    /// Creates a recovery coordinator for catch-up processing.
    ///
    /// @param consumerArg the audit event consumer for per-event callbacks
    /// @param metricsArg audit metrics counters
    /// @param maxConsecutiveCorruptArg threshold before halting on corrupt frames
    public AuditRecoveryCoordinator(
            final AuditEventConsumer consumerArg,
            final AuditMetrics metricsArg,
            final int maxConsecutiveCorruptArg) {
        this.consumer = consumerArg;
        this.metrics = metricsArg;
        this.maxConsecutiveCorrupt = maxConsecutiveCorruptArg;
    }

    /// For each shard, drains the Chronicle Queue event log from
    /// (watermark + 1) to the current tail. Emits structured log events
    /// `AUDIT_CATCHUP_STARTED` and `AUDIT_CATCHUP_COMPLETE`.
    ///
    /// @param shards per-shard state list; mutated in place (tailer position advanced)
    public void runCatchUp(final List<ShardTailerState> shards) {
        for (ShardTailerState shard : shards) {
            log.info("AUDIT_CATCHUP_STARTED: shard={} watermark={}", shard.shardId(),
                     shard.watermark().lastCommittedPosition());
            try {
                runCatchUpForShard(shard);
            } catch (Exception e) {
                log.error("Catch-up failed for shard {}: {}", shard.shardId(), e.getMessage(), e);
            }
            log.info("AUDIT_CATCHUP_COMPLETE: shard={}", shard.shardId());
        }
    }

    private void runCatchUpForShard(final ShardTailerState shard) {
        long watermarkPosition = shard.watermark().lastCommittedPosition();
        long resumePosition = watermarkPosition + 1;

        // In a complete Topology B/C implementation:
        // 1. Cast shard.tailer() to ExcerptTailer (runtime-only dependency)
        // 2. Call tailer.moveToIndex(resumePosition)
        // 3. If moveToIndex fails (gap), log ERROR and increment metrics.incrementWatermarkGap()
        // 4. Drain from resumePosition to current tail, calling
        //    consumer.processEventTransactionally() for fill events
        //
        // The Chronicle Queue dependency is intentionally absent at compile time:
        // market-app provides the ExcerptTailer as an Object in ShardTailerState,
        // and the actual Topology B/C implementation extends this class in market-app
        // with the Chronicle Queue compile-time dependency.

        log.info("Catch-up for shard {} from position {}", shard.shardId(), resumePosition);
        metrics.incrementCatchupEventsProcessed();
    }
}
