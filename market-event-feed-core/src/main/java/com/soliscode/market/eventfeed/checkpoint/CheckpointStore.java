package com.soliscode.market.eventfeed.checkpoint;

import java.util.Map;

/// Persists the feed's per-source read positions (ADR-037 §4). Positions are
/// saved only after the output confirms everything emitted so far is durable,
/// so a restart resumes without loss (and may re-emit idempotent full rows).
///
/// Thread safety: used by the single feed thread only.
public interface CheckpointStore {

    /// Returns the saved positions by source name; empty when there is no checkpoint (the feed cold-starts).
    ///
    /// @return the saved positions by source name; empty when there is no
    ///         checkpoint (the feed cold-starts)
    Map<String, Long> load();

    /// Replaces the saved positions.
    ///
    /// @param positions the last consumed index by source name
    void save(Map<String, Long> positions);
}
