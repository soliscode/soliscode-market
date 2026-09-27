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
}
