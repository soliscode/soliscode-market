/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed;

import com.soliscode.market.eventfeed.source.OpenResult;

/// Turns the records of one source into feed output (ADR-037 §3). Projections
/// are registered per source with [FeedRuntime.Builder#source] and invoked on
/// the single feed thread, in source order.
///
/// @param <R> the source's record type. Record instances may be reused
///            flyweights: a projection must copy anything it keeps.
///
/// Thread safety: called from the feed thread only.
@FunctionalInterface
public interface Projection<R> {

    /// Handles one source record.
    ///
    /// @param record the decoded record (valid only for the duration of the call)
    /// @param srcSeq the record's source queue index, for [FeedRow#SOURCE_SEQ]
    /// @param sink the output to emit to
    void onRecord(R record, long srcSeq, FeedSink sink);

    /// Called when the source (re)starts without a usable checkpoint:
    /// [OpenResult#COLD_START] (no checkpoint) or [OpenResult#GAP] (the
    /// checkpointed position no longer exists). The source then replays from
    /// its first retained record; a projection whose state cannot be rebuilt
    /// from the retained records alone resynchronises here (ADR-037 §4).
    ///
    /// @param reason why the source restarted from its beginning
    /// @param sink the output to emit to
    default void onSourceReset(final OpenResult reason, final FeedSink sink) {
    }

    /// Called once per runtime cycle, whether or not the source produced records, so a projection
    /// can do time-based work without a record to trigger it — e.g. retrying a resynchronisation
    /// that failed (T-0189). Must be cheap and must not block for long: it runs on the feed thread.
    ///
    /// @param nowMillis the runtime clock, epoch millis
    /// @param sink the output to emit to
    default void onTick(final long nowMillis, final FeedSink sink) {
    }
}
