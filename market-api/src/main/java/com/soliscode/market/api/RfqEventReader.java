/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import org.jspecify.annotations.Nullable;

/// ADR 048 (T-0306): reads the RFQ event journal in order, from a position of its own.
///
/// Thread safety: one thread per reader.
public interface RfqEventReader extends AutoCloseable {

    /// The next event, if one has been written.
    ///
    /// @return the event, or `null` when the reader is at the journal's end
    @Nullable RfqEvent poll();

    /// The position of the event the last [#poll] returned (the reader's start before any).
    ///
    /// @return the position
    long position();

    @Override
    void close();
}
