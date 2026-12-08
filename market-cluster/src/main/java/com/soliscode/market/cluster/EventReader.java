/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import org.agrona.DirectBuffer;

/// T-0616: how a reader of a shard's output reads its service's events from the bodies of
/// [ClusterProtocol#OUT_EVENT] records.
///
/// Thread safety: one reader thread. A reader allocates nothing per event.
///
/// @param <E> the service's event
public interface EventReader<E> {

    /// Reads an event.
    ///
    /// @param buffer the record
    /// @param offset where the event's body starts
    /// @param length the body's length
    /// @return the event: a view that the reader reuses, valid until its next call
    E read(DirectBuffer buffer, int offset, int length);

    /// The shortest body an event record can have: what a reader of the record reads of it, and what
    /// the recording's record check checks.
    ///
    /// @return the length
    int shortestBody();

    /// T-0614 (ADR 066, section 3): the service's largest record, header included: what a reader holds
    /// and reassembles, and what the recording's record check checks.
    ///
    /// @return the length; matching's [ClusterProtocol#MAX_RECORD_LENGTH] by default
    default int maxRecordLength() {
        return ClusterProtocol.MAX_RECORD_LENGTH;
    }
}
