/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed;

/// T-0524 (ADR 063, section 4): the identity of the record an event record of the feed was made from, which a
/// reader of an event topic drops repeats by (`eventId`, record version 4 of `trades`).
///
/// - A matching cluster's output record: `<incarnation hex>:<shard>:<command number>:<count>`, with each part.
/// - A queue's record (off a cluster: matching's event log; until step 9): `q:<source>:<index>`, with incarnation
///   0, the source as the shard, the index as the command number and count 0.
///
/// T-0617 (ADR 067, section 8): RFQ's records, in every topology, are its output's records: the first form, shard 15.
///
/// @param text the identity as one string
/// @param incarnation the log incarnation; 0 for a queue's record
/// @param shard the shard; for a queue's record, its source (0, matching)
/// @param commandNumber the command number; for a queue's record, its index
/// @param count the count within the command, from 1; 0 for a queue's record
public record EventId(String text, long incarnation, int shard, long commandNumber, int count) {

    /// The source of matching's events off a cluster.
    public static final int QUEUE_MATCHING = 0;

    /// The identity of a matching cluster's output record.
    ///
    /// @param incarnation its incarnation
    /// @param shard its shard
    /// @param commandNumber its command number
    /// @param count its count within the command
    /// @return the identity
    public static EventId ofOutput(final long incarnation, final int shard, final long commandNumber,
            final int count) {
        return new EventId(Long.toHexString(incarnation) + ":" + shard + ":" + commandNumber + ":" + count,
                incarnation, shard, commandNumber, count);
    }

    /// The identity of a queue's record.
    ///
    /// @param source the queue: [#QUEUE_MATCHING]
    /// @param index the record's index
    /// @return the identity
    public static EventId ofQueue(final int source, final long index) {
        return new EventId("q:" + source + ":" + index, 0L, source, index, 0);
    }

    /// Where the identity of the record being projected comes from: the source that delivers it.
    @FunctionalInterface
    public interface Current {

        /// Off a cluster: a record of matching's event log is known by its index.
        Current QUEUE = srcSeq -> ofQueue(QUEUE_MATCHING, srcSeq);

        /// T-0617: no source gives the identity: a projection given a record under it is wired wrongly.
        Current NONE = srcSeq -> {
            throw new IllegalStateException("no source gives the identity of record " + srcSeq);
        };

        /// The identity of the record being projected.
        ///
        /// @param srcSeq the record's index in its source
        /// @return its identity
        EventId of(long srcSeq);
    }
}
