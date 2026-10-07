package com.soliscode.market.session;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.EventLogTailer;
import com.soliscode.market.api.EventLogTailerSupplier;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.MatchingEvent;

/// On startup (Topology B/C): reads the matching-layer event log from the last watermark position
/// to the current tail, rebuilding session state.
///
/// Chronicle Queue dependency is a documented exception to the "depends only on market-api"
/// rule (analogous to ADR 010 for market-sequencer).
///
/// Steps:
///
///   - Read watermark from `SessionEventLogWatermark`
///   - Open Chronicle Queue tailer at watermark position
///   - For each `MatchingEvent`: look up `MutableOrderContext` from
///       `OrderContextStore`, pass to `ExecutionReportBuilder` to update fill tracking
///   - Advance watermark to current tail
///   - Call `DuplicateEventFilter.primeFromCatchUp(int, long)` per shard
///   - Set `recoveryComplete` flag on caller
///
///
///
/// Thread safety: called from the recovery thread before any session threads start.
public final class EventLogCatchUpReader {

    /// Result returned by `catchUp()`.
    ///
    /// @param highWatermark the highest `eventSeqNo` seen across all shards
    /// @param eventCount total number of events replayed from the log
    public record CatchUpResult(long highWatermark, long eventCount) {}

    private static final Logger log = LoggerFactory.getLogger(EventLogCatchUpReader.class);

    private final SessionEventLogWatermark watermark;
    private final OrderContextStore orderContextStore;
    private final ArtioExecutionReportBuilder execReportBuilder;
    private final DuplicateEventFilter duplicateEventFilter;
    private final int shardCount;

    /// Chronicle Queue tailer supplier — injected by market-app to avoid compile-time
    /// dependency on Chronicle Queue classes in this interface.
    private final EventLogTailerSupplier tailerSupplier;

    /// Creates a catch-up reader wired to the given session-layer components.
    ///
    /// @param watermarkArg the watermark tracker for the event log position
    /// @param orderContextStoreArg the store for looking up order contexts during replay
    /// @param execReportBuilderArg the builder for replaying fill tracking
    /// @param duplicateEventFilterArg the filter to prime after catch-up
    /// @param shardCountArg the number of matching shards
    /// @param tailerSupplierArg supplier for the event log tailer implementation
    public EventLogCatchUpReader(
            final SessionEventLogWatermark watermarkArg,
            final OrderContextStore orderContextStoreArg,
            final ArtioExecutionReportBuilder execReportBuilderArg,
            final DuplicateEventFilter duplicateEventFilterArg,
            final int shardCountArg,
            final EventLogTailerSupplier tailerSupplierArg) {
        this.watermark = watermarkArg;
        this.orderContextStore = orderContextStoreArg;
        this.execReportBuilder = execReportBuilderArg;
        this.duplicateEventFilter = duplicateEventFilterArg;
        this.shardCount = shardCountArg;
        this.tailerSupplier = tailerSupplierArg;
    }

    /// Performs the catch-up read. Returns when the current tail is reached.
    ///
    /// @return result containing the highest event sequence number seen and
    ///         the total count of events replayed
    public CatchUpResult catchUp() {
        long startPosition = watermark.read();
        log.info("Starting event-log catch-up from position {}", startPosition);

        long[] highWatermarks = new long[shardCount];
        long eventCount = 0;

        try {
            EventLogTailer tailer = tailerSupplier.openAt(startPosition);
            MatchingEvent event;
            while ((event = tailer.poll()) != null) {
                // T-0190: skip venue-state events (PHASE_CHANGE, KILL_SWITCH_ACK, PRICE_REFERENCE,
                // the recovery fence) — their orderId field is an instrument or target id, which
                // could collide with a real order id.
                if (!EventType.isExecutionReport(event.eventType())) {
                    continue;
                }
                long orderId = event.orderId();
                MutableOrderContext ctx = orderContextStore.get(orderId);
                if (ctx != null) {
                    // Replay fill tracking — shardId 0 used during catch-up (dedup disabled)
                    execReportBuilder.build(event, ctx, 0);
                }
                // Track high-water mark per shard; single shard in Topology B
                int shardId = 0;
                if (event.eventSeqNo() > highWatermarks[shardId]) {
                    highWatermarks[shardId] = event.eventSeqNo();
                }
                eventCount++;
            }
            long endPosition = tailer.currentPosition();
            watermark.advance(endPosition);
            log.info("Event-log catch-up complete: {} events replayed, watermark={}",
                    eventCount, endPosition);
        } catch (Exception e) {
            log.error("Event-log catch-up failed", e);
            throw new RuntimeException("Event-log catch-up failed", e);
        }

        // Prime duplicate filter for each shard
        for (int i = 0; i < shardCount; i++) {
            duplicateEventFilter.primeFromCatchUp(i, highWatermarks[i]);
        }

        return new CatchUpResult(highWatermarks[0], eventCount);
    }

}
