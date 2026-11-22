/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import org.jspecify.annotations.Nullable;

/// Minimal tailer abstraction for reading `MatchingEvent` entries from
/// the event log.
///
/// Implementations include a Chronicle Queue tailer adapter (Topology B),
/// `EventLogRelayTransport` over TCP (Topology C), and test stubs. ADR 045: it is how the session
/// layer reads matching's [EventJournal], live and at start-up; the event a `poll()` returns is
/// valid until the next `poll()`.
///
/// Thread safety: NOT thread-safe. Called from a single consumer thread.
public interface EventLogTailer {

    /// Returns the next event from the log, or `null` if at the tail.
    ///
    /// @return the next matching event, or `null`
    @Nullable MatchingEvent poll();

    /// Returns the current tailer position (for advancing the watermark).
    ///
    /// @return the current log position
    long currentPosition();

    /// ADR 045 — The position of the last event written to the journal this reads, for the
    /// reader's lag; `-1` if it cannot tell.
    ///
    /// @return the tail position, or `-1`
    default long tailPosition() {
        return -1L;
    }

    /// Releases what the reader holds. The default does nothing.
    default void close() {
    }
}
