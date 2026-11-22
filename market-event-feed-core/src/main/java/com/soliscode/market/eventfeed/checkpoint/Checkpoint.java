/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.checkpoint;

import java.util.Map;

/// What a feed saves to resume exactly (ADR-037 §4, T-0197): the last consumed index of each source
/// and the state of every stateful projection ([com.soliscode.market.eventfeed.StatefulProjection]),
/// both taken at the same point between two records.
///
/// @param positions the last consumed index by source name
/// @param states each stateful projection's state by its key
public record Checkpoint(Map<String, Long> positions, Map<String, byte[]> states) {

    /// No checkpoint: the feed cold-starts.
    public static final Checkpoint EMPTY = new Checkpoint(Map.of(), Map.of());

    /// Copies both maps.
    ///
    /// @param positions the last consumed index by source name
    /// @param states each stateful projection's state by its key
    public Checkpoint {
        positions = Map.copyOf(positions);
        states = Map.copyOf(states);
    }

    /// Returns a checkpoint of positions only.
    ///
    /// @param positions the last consumed index by source name
    /// @return the checkpoint
    public static Checkpoint of(final Map<String, Long> positions) {
        return new Checkpoint(positions, Map.of());
    }
}
