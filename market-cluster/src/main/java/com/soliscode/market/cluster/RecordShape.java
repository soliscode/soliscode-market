/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

/// T-0614 (ADR 066, section 3): the lengths of a service's output records that a reader of its recording
/// checks: the shortest body of an [ClusterProtocol#OUT_EVENT] record, and the longest record, header
/// included.
///
/// @param shortestBody the shortest event body
/// @param longestRecord the longest record
public record RecordShape(int shortestBody, int longestRecord) {

    /// A matching shard's records.
    public static final RecordShape MATCHING =
            new RecordShape(MatchingEventReader.SHORTEST_BODY, ClusterProtocol.MAX_RECORD_LENGTH);

    /// Checks the lengths.
    ///
    /// @throws IllegalArgumentException if the longest record is shorter than matching's, or the body
    ///         negative
    public RecordShape {
        if (shortestBody < 0 || longestRecord < ClusterProtocol.MAX_RECORD_LENGTH) {
            throw new IllegalArgumentException("A record shape of " + shortestBody + " and " + longestRecord);
        }
    }

    /// The shape of the records an event reader reads.
    ///
    /// @param reader the reader
    /// @return the shape
    public static RecordShape of(final EventReader<?> reader) {
        return new RecordShape(reader.shortestBody(), reader.maxRecordLength());
    }
}
