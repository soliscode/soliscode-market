/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Supplier of an `EventLogTailer`. Implemented in `market-app` to isolate
/// the Chronicle Queue compile dependency from consumer modules.
///
/// Thread safety: implementations must be safe to call from the recovery thread and from the
/// outbound-event poller's thread.
@FunctionalInterface
public interface EventLogTailerSupplier {

    /// Opens a tailer of the events after the given position (ADR 045: a position is the last
    /// event a reader has read; 0 reads from the start).
    ///
    /// @param position the position to read after
    /// @return the opened tailer
    EventLogTailer openAt(long position);
}
