/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.audit;

import java.util.List;

/// T-0307 (ADR 049): where audit records are written (trade records; T-0309 best-execution records),
/// with each durable source's position.
///
/// Thread safety: the recorder's thread only.
public interface AuditStore {

    /// The position kept for a durable source, or -1 if none is kept (the first start).
    ///
    /// @param source the source's id
    /// @return the position, or -1
    long position(int source);

    /// Writes records and, for a durable source, the position they were read up to, so that neither
    /// is kept without the other (or, without a transaction, the position never before the records).
    ///
    /// @param records the records, possibly none
    /// @param source the source's id, or -1 for the pollers' feed (no position kept)
    /// @param position the position read up to (ignored for the feed)
    /// @throws AuditWriteException if they were not written; nothing is recorded as written, and
    ///         the same records are written again
    void write(List<? extends AuditRecord> records, int source, long position);

    /// Releases what the store holds.
    void close();
}
