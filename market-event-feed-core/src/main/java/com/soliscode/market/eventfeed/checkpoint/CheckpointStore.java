/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.checkpoint;

/// Persists the feed's per-source read positions and its stateful projections' state (ADR-037 §4,
/// T-0197). A checkpoint is saved only after the output confirms everything emitted so far is
/// durable, so a restart resumes exactly where it left off (and may re-emit idempotent full rows).
///
/// Thread safety: used by the single feed thread only.
public interface CheckpointStore {

    /// Returns the saved checkpoint; [Checkpoint#EMPTY] when there is none (the feed cold-starts).
    ///
    /// @return the saved checkpoint
    Checkpoint load();

    /// Replaces the saved checkpoint.
    ///
    /// @param checkpoint the positions and projection states to save
    void save(Checkpoint checkpoint);
}
