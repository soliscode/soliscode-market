/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import org.jspecify.annotations.Nullable;

/// Interface for reading a typed stream of EOD-relevant events from the event log or audit store.
///
/// Abstracts the difference between Chronicle Queue (Topology B/C) and audit store access.
/// Returned events may be FillEvent, BustEvent, CorrectionEvent, or EodCutEvent.
///
/// Thread safety: single-threaded access only. Each EodProcessor
/// holds its own instance. Feature 029.
public interface EodEventSource extends AutoCloseable {

    /// Positions the source at the given event log position.
    /// Subsequent calls to `next()` will start from this position.
    ///
    /// @param position the event log position to seek to
    void seekTo(long position);

    /// Returns true if there is at least one unread event at or before `maxSeqNo`.
    ///
    /// @param maxSeqNo the maximum sequence number to consider
    /// @return `true` if at least one unread event exists
    boolean hasNext(long maxSeqNo);

    /// Returns the next event, which may be a [FillEvent], [BustEvent],
    /// [CorrectionEvent], or [EodCutEvent]. Returns null if no event is available.
    ///
    /// The returned object is valid only until the next call to `next()`.
    ///
    /// @return the next event, or `null`
    @Nullable Object next();

    /// Returns the log position of the most recently returned event.
    ///
    /// @return the current log position
    long currentPosition();

    @Override
    void close();
}
