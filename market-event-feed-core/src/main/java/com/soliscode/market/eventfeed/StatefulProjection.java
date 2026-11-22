/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed;

/// A projection whose in-memory state is saved with the feed's checkpoint (ADR-037 §4, T-0197), so a
/// feed that resumes from its checkpointed positions continues with exactly the state an
/// uninterrupted run would have — e.g. `trade-stats` totals, or a conflated row that changed but
/// was not yet emitted.
///
/// The feed takes the state between two records, together with the source positions, and restores
/// it into the freshly built projection before reading on. A source that then opens cold or with a
/// gap resets its projections as usual, discarding the restored state.
///
/// Thread safety: feed thread only.
public interface StatefulProjection {

    /// A stable name, unique among the feed's projections, under which the state is saved.
    ///
    /// @return the state key
    String stateKey();

    /// Serializes the current state.
    ///
    /// @return the state
    byte[] saveState();

    /// Replaces the state with one returned by [#saveState].
    ///
    /// @param state the saved state
    void restoreState(byte[] state);
}
