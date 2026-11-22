/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.source;

/// A read-only source of venue records (ADR-037 §1): one of the venue's
/// Chronicle Queues, decoded into records of type `R`.
///
/// Lifecycle: the runtime calls [#tryOpen] until it returns something other
/// than [OpenResult#NOT_PRESENT], then [#poll]s it. A source never writes to,
/// creates, or holds the lifecycle of the venue's files (rules I-2, I-3).
///
/// @param <R> the decoded record type (may be a reused flyweight)
///
/// Thread safety: NOT thread-safe; used by the single feed thread.
public interface FeedSource<R> extends AutoCloseable {

    /// Position value meaning "no record consumed yet".
    long NO_POSITION = -1L;

    /// Lag value meaning "unknown" (source not open).
    long UNKNOWN_LAG = -1L;

    /// Returns the stable source name used in checkpoints and `feed-status`.
    ///
    /// @return the stable source name used in checkpoints and `feed-status`
    String name();

    /// Returns `true` once [#tryOpen] has succeeded.
    ///
    /// @return `true` once [#tryOpen] has succeeded
    boolean isOpen();

    /// Opens the source if its queue exists, positioned just after
    /// `resumeAfter`.
    ///
    /// @param resumeAfter the last consumed index from the checkpoint, or
    ///        [#NO_POSITION] to start from the first retained record
    /// @return what happened; [OpenResult#NOT_PRESENT] leaves the source closed
    /// @throws IllegalStateException if the source is already open
    OpenResult tryOpen(long resumeAfter);

    /// Consumes at most one record, passing it to `handler` if it decodes.
    ///
    /// @param handler receives the decoded record and its index
    /// @return `true` if a record was consumed (the position advanced), `false`
    ///         if the source is closed or at its tail
    boolean poll(RecordHandler<R> handler);

    /// Returns the index of the last consumed record, or [#NO_POSITION].
    ///
    /// @return the index of the last consumed record, or [#NO_POSITION]
    long position();

    /// Returns the number of records after [#position] up to the queue's tail, or [#UNKNOWN_LAG] if not open or not
    /// computable.
    ///
    /// @return the number of records after [#position] up to the queue's tail,
    ///         or [#UNKNOWN_LAG] if not open or not computable
    long lag();

    /// Releases the queue mapping. Never writes to the venue's files.
    @Override
    void close();

    /// Receives decoded records from [FeedSource#poll].
    ///
    /// @param <R> the record type
    @FunctionalInterface
    interface RecordHandler<R> {

        /// Receives one decoded record.
        ///
        /// @param record the decoded record (valid only during the call)
        /// @param index the record's queue index
        void onRecord(R record, long index);
    }
}
