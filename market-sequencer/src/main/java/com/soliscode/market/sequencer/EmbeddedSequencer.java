/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.sequencer;

import java.util.concurrent.atomic.AtomicLong;

/// Topology A embedded sequencer: assigns monotonic sequence numbers to commands without a
/// separate thread or durable log.
///
/// In single-process mode, the session thread calls `.sequence()` directly before
/// passing the command to the matching layer via `InProcessTransport`. The sequence number
/// is embedded in the command object or wrapper.
///
/// For AdminCommand frames, `market-app` wires `InProcessAdminTransport` to call
/// `sequenceAdmin()` and then invoke
/// `SequencerAdminCommandHandler.onSequenced`
/// directly on the calling thread.
///
/// Thread safety: `.sequence()` is called from multiple session threads. Uses an
/// `AtomicLong` for thread-safe sequence assignment.
public final class EmbeddedSequencer {

    private final AtomicLong counter = new AtomicLong(0L);

    /// Creates a new `EmbeddedSequencer` starting from sequence number 0.
    public EmbeddedSequencer() { /* default */ }

    /// Assigns the next sequence number.
    ///
    /// @return a monotonically increasing sequence number (starts at 1)
    public long sequence() {
        return counter.incrementAndGet();
    }

    /// Returns the last-assigned sequence number.
    /// Used for metrics and diagnostics.
    ///
    /// @return the last-assigned sequence number, or `0` if none assigned yet
    public long lastAssigned() {
        return counter.get();
    }
}
