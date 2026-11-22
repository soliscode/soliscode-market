/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.audit;

import java.util.concurrent.atomic.AtomicLong;

/// T-0307: the audit recorder's counters: records written, writes that failed (each retried).
///
/// Thread safety: thread-safe.
public class AuditMetrics {

    private final AtomicLong recordsWritten = new AtomicLong();
    private final AtomicLong writeFailures = new AtomicLong();

    /// Creates the counters.
    public AuditMetrics() {
    }

    /// Counts records written.
    ///
    /// @param count how many
    public void recordsWritten(final int count) {
        recordsWritten.addAndGet(count);
    }

    /// Counts a write that failed.
    public void writeFailed() {
        writeFailures.incrementAndGet();
    }

    /// The records written so far.
    ///
    /// @return the count
    public long recordsWritten() {
        return recordsWritten.get();
    }

    /// The writes that failed so far.
    ///
    /// @return the count
    public long writeFailures() {
        return writeFailures.get();
    }
}
