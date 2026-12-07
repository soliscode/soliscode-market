/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.audit;

import java.util.List;

import org.jspecify.annotations.Nullable;

/// T-0307 (ADR 049): where the audit recorder reads executions from: a queue on disk it tails, with
/// a durable position nothing waits for, or the pollers' feed ([AuditFeed]).
///
/// Thread safety: [#poll] and [#position] on the recorder's thread only.
public interface AuditSource {

    /// The source's id, the `source` of its records: [TradeRecord#SOURCE_MATCHING] or
    /// [TradeRecord#SOURCE_RFQ].
    ///
    /// @return the id
    int id();

    /// Whether the source is a queue whose position survives a restart, so that the recorder keeps
    /// its position and resumes after it.
    ///
    /// @return `true` for a tailed queue on disk
    boolean durable();

    /// Reads up to `max` events, adding the record of each one audit records.
    ///
    /// @param into where the records go
    /// @param max the most events to read
    /// @return the number of events read (records or not); 0 when there is none
    int poll(List<AuditRecord> into, int max);

    /// The position of the last event read (for a durable source).
    ///
    /// @return the position
    long position();

    /// Called on the recorder's thread before the first [#poll] (again after it threw, and after a
    /// [#close] when the recorder runs again): a durable
    /// source takes the position the store keeps, or records its first start's. The default does
    /// nothing.
    ///
    /// @param store the store
    default void begin(final AuditStore store) {
    }

    /// T-0524 (ADR 063, section 2): for a source of a matching cluster's output, the place reached in each shard
    /// read since the last write, which the recorder writes with the batch's records
    /// ([AuditStore#writeOutput]); `null` for any other source, whose [#position] is written. Called only after
    /// a [#poll], for the batch it read.
    ///
    /// @return the places, or `null`
    default @Nullable List<OutputPlace> outputPlaces() {
        return null;
    }

    /// Releases what the source holds, on the recorder's thread when its run ends. A source the
    /// recorder runs again reads on from where it was, its readers opened again on the new thread.
    /// The default does nothing.
    default void close() {
    }
}
