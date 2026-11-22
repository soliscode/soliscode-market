/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.checkpoint;

/// A [CheckpointStore] that keeps nothing: every start is a cold start. Used by
/// the dev-mode WebUI output (ADR-037 §4), which rebuilds its state on each
/// plugin start.
public final class NoCheckpointStore implements CheckpointStore {

    /// Creates a store that keeps nothing.
    public NoCheckpointStore() {
    }

    @Override
    public Checkpoint load() {
        return Checkpoint.EMPTY;
    }

    @Override
    public void save(final Checkpoint checkpoint) {
        // intentionally discarded
    }
}
