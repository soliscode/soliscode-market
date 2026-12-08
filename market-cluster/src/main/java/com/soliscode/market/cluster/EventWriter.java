/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import org.agrona.concurrent.UnsafeBuffer;

/// T-0616: how a shard's service writes its events into the body of an [ClusterProtocol#OUT_EVENT]
/// record. [OutputStream] hands it every message the service sends; the writer encodes the ones that
/// are its events.
///
/// Thread safety: the service thread only. A writer allocates nothing.
@FunctionalInterface
interface EventWriter {

    /// Encodes a message, if it is one of the service's events.
    ///
    /// @param message a message the service sent
    /// @param buffer where the record is built; its `byteBuffer()` is a direct buffer
    /// @param offset where the event's body starts
    /// @return the body's length, or -1 if the message is not an event of the service
    int write(Object message, UnsafeBuffer buffer, int offset);

    /// T-0614 (ADR 066, section 3): the service's largest record, header included: the size of the
    /// output ring's slots and of the encode buffer.
    ///
    /// @return the length; matching's [ClusterProtocol#MAX_RECORD_LENGTH] by default
    default int maxRecordLength() {
        return ClusterProtocol.MAX_RECORD_LENGTH;
    }
}
