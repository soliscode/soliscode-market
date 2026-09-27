package com.soliscode.market.eventfeed.checkpoint;

import java.util.Map;

/// A [CheckpointStore] that keeps nothing: every start is a cold start. Used by
/// the dev-mode WebUI output (ADR-037 §4), which rebuilds its state on each
/// plugin start.
public final class NoCheckpointStore implements CheckpointStore {

    /// Creates a store that keeps nothing.
    public NoCheckpointStore() {
    }

    @Override
    public Map<String, Long> load() {
        return Map.of();
    }

    @Override
    public void save(final Map<String, Long> positions) {
        // intentionally discarded
    }
}
