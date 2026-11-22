/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.EventLogTailer;
import com.soliscode.market.api.EventLogTailerSupplier;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.RealTime;

/// The start-up rebuild of the order contexts' fill state from matching's event journal
/// (ADR 045): the first part of the one reading of the journal that live delivery continues.
///
/// It reads the events after the kept **rebuild-from** position, up to the **reported** position
/// ([SessionJournalPosition]), and applies each execution to its order's context through the
/// report builder, sending nothing. Then it records each changed order's fill state in the context
/// log, as of reported, and rebuild-from moves up to reported (T-0389: the context log holds no
/// other fill state, so the next start's rebuild begins from those records), and each closed order
/// is registered for the retention (T-0402). The outbound-event poller then reads the events after
/// reported and reports them as usual: those the previous run made but did not report (while the
/// session layer was down, for example) are reported then.
///
/// Thread safety: called from the recovery thread before the poller starts.
public final class EventLogCatchUpReader {

    /// Result returned by `catchUp()`.
    ///
    /// @param highWatermark the highest `eventSeqNo` seen across all shards
    /// @param eventCount total number of events replayed from the log
    public record CatchUpResult(long highWatermark, long eventCount) {}

    private static final Logger LOG = LoggerFactory.getLogger(EventLogCatchUpReader.class);

    private final SessionJournalPosition positions;
    private final OrderContextStore orderContextStore;
    private final ArtioExecutionReportBuilder execReportBuilder;
    private final DuplicateEventFilter duplicateEventFilter;
    private final int shardCount;

    /// Opens a reader of the events after a position — injected by market-app, which knows the
    /// journal's form.
    private final EventLogTailerSupplier tailerSupplier;
    private volatile boolean rebuilt;

    /// Creates the rebuild.
    ///
    /// @param positionsArg the session's positions in the journal
    /// @param orderContextStoreArg the store for looking up order contexts during replay
    /// @param execReportBuilderArg the builder for replaying fill tracking
    /// @param duplicateEventFilterArg the filter to prime after catch-up
    /// @param shardCountArg the number of matching shards
    /// @param tailerSupplierArg opens a reader of the events after a position
    public EventLogCatchUpReader(
            final SessionJournalPosition positionsArg,
            final OrderContextStore orderContextStoreArg,
            final ArtioExecutionReportBuilder execReportBuilderArg,
            final DuplicateEventFilter duplicateEventFilterArg,
            final int shardCountArg,
            final EventLogTailerSupplier tailerSupplierArg) {
        this.positions = positionsArg;
        this.orderContextStore = orderContextStoreArg;
        this.execReportBuilder = execReportBuilderArg;
        this.duplicateEventFilter = duplicateEventFilterArg;
        this.shardCount = shardCountArg;
        this.tailerSupplier = tailerSupplierArg;
    }

    /// Rebuilds the fill state: the events after rebuild-from, up to reported.
    ///
    /// @return result containing the highest event sequence number seen and
    ///         the total count of events replayed
    public CatchUpResult catchUp() {
        long from = positions.rebuildFrom();
        long upTo = positions.reported();
        LOG.info("Rebuilding the order contexts from the event journal: after {} up to {}", from, upTo);

        long[] highWatermarks = new long[shardCount];
        long eventCount = 0;
        Set<MutableOrderContext> rebuiltOrders = Collections.newSetFromMap(new IdentityHashMap<>());

        EventLogTailer tailer = tailerSupplier.openAt(from);
        try {
            MatchingEvent event;
            while (upTo > from && (event = tailer.poll()) != null) {
                long position = tailer.currentPosition();
                if (position > upTo) {
                    break; // not reported yet: the poller reports it
                }
                // T-0190: skip venue-state events (PHASE_CHANGE, KILL_SWITCH_ACK, PRICE_REFERENCE,
                // the recovery fence) — their orderId field is an instrument or target id, which
                // could collide with a real order id.
                if (!EventType.isExecutionReport(event.eventType())) {
                    continue;
                }
                MutableOrderContext ctx = orderContextStore.get(event.orderId());
                // T-0378: a refusal of a cancel or cancel/replace (ADR 038) changed the context
                // only as the context log records (the rename undone, the request ended); taken
                // for the order's own rejection it would close a live order. It still counts
                // towards the high watermark below.
                // T-0389: an event at or before the position the order's recorded fill state is as
                // of is in that state already (a restart after the record, before rebuild-from moved).
                if (ctx != null && event.refusedCommandType() == 0 && position > ctx.fillStateAsOf()) {
                    // Replay fill tracking (dedup disabled); requests stay as the log left them
                    execReportBuilder.rebuild(event, ctx);
                    rebuiltOrders.add(ctx);
                }
                if (event.eventSeqNo() > highWatermarks[0]) {
                    highWatermarks[0] = event.eventSeqNo();
                }
                eventCount++;
            }
            // T-0389: the context log keeps no fill state as it changes, so before rebuild-from
            // moves past these events it records each changed order's state as of upTo.
            for (final MutableOrderContext ctx : rebuiltOrders) {
                orderContextStore.fillStateRebuilt(ctx, upTo);
            }
            positions.rebuildFrom(upTo);
            // T-0402: the closed orders, rebuilt here or replayed closed, are released after the
            // retention as the live route's are.
            int closed = orderContextStore.closedOnRestart(RealTime.millis());
            LOG.info("Order contexts rebuilt: {} events read, {} orders' fill state recorded, {} closed orders kept "
                    + "for the retention; rebuild-from is now {}", eventCount, rebuiltOrders.size(), closed, upTo);
        } catch (final RuntimeException e) {
            LOG.error("Event-journal rebuild failed", e);
            throw new IllegalStateException("Event-journal rebuild failed", e);
        } finally {
            tailer.close();
        }

        for (int i = 0; i < shardCount; i++) {
            duplicateEventFilter.primeFromCatchUp(i, highWatermarks[i]);
        }
        rebuilt = true;
        return new CatchUpResult(highWatermarks[0], eventCount);
    }

    /// Whether the rebuild is done: the outbound-event poller reads the journal only after it.
    ///
    /// @return whether [#catchUp] has completed
    public boolean rebuilt() {
        return rebuilt;
    }
}
