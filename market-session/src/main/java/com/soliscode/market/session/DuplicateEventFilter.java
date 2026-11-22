/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import com.soliscode.market.api.MatchingEvent;

/// Per-session duplicate event detection using `eventSeqNo` from `MatchingEvent`.
///
/// In Topology B/C, after an unplanned matching-layer failover, the same `MatchingEvent`s
/// may be replayed from the event log before the session layer has a chance to update its watermark.
/// This filter discards events whose `eventSeqNo` is not strictly greater than the last
/// processed value, ensuring each event is acted on exactly once.
///
/// In Topology A, `eventSeqNo()` is always `0` — the filter is a no-op (all events
/// pass).
///
/// Thread safety: single-threaded per session. Each `SessionHandler` owns its own instance;
/// no sharing across sessions.
public final class DuplicateEventFilter {

    private final long[] lastProcessedEventSeqNo;

    /// Creates a filter with one high-water mark slot per shard.
    ///
    /// @param shardCount number of matching shards
    public DuplicateEventFilter(final int shardCount) {
        this.lastProcessedEventSeqNo = new long[shardCount];
    }

    /// Returns `true` if the event should be processed, `false` if it is a duplicate.
    ///
    /// @param event the matching event
    /// @param shardId the shard index this event arrived from
    /// @return `true` if the event should be processed
    public boolean accept(final MatchingEvent event, final int shardId) {
        long seqNo = event.eventSeqNo();
        if (seqNo > 0 && seqNo <= lastProcessedEventSeqNo[shardId]) {
            return false;
        }
        if (seqNo > lastProcessedEventSeqNo[shardId]) {
            lastProcessedEventSeqNo[shardId] = seqNo;
        }
        return true;
    }

    /// Primes the high-water mark for the given shard after event-log catch-up.
    /// Called by `EventLogCatchUpReader` before any session thread accesses the filter.
    ///
    /// @param shardId the shard index
    /// @param highWaterEventSeqNo the last event sequence number processed during catch-up
    public void primeFromCatchUp(final int shardId, final long highWaterEventSeqNo) {
        if (highWaterEventSeqNo > lastProcessedEventSeqNo[shardId]) {
            lastProcessedEventSeqNo[shardId] = highWaterEventSeqNo;
        }
    }
}
