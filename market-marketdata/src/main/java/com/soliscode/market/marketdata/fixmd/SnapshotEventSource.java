/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.fixmd.spi.events.SnapshotEvent;

/// Callback used by [MdFixEventDispatcher] to synthesise a [SnapshotEvent] from
/// current depth-cache state when the pre-overflow coalesce path upgrades an
/// incoming `BookDelta` to a `35=W` (per `substrate-refactor-design.md §5`).
///
/// The dispatcher does not own a depth cache directly — it receives events
/// that already carry the per-event data needed by the plugin's
/// `encodeIncrementalRefreshBody`. To upgrade a delta to a snapshot, the
/// dispatcher needs a fresh `SnapshotEvent` covering the instrument's full
/// book at the current dispatch instant; the bridge (which owns
/// `DepthCacheStore`) supplies it via this callback.
///
/// Returns `null` when no snapshot can be synthesised (e.g. depth cache
/// empty); the dispatcher falls back to the original delta in that case.
///
/// **Threading**: invoked only on the matching dispatch thread. The returned
/// flyweight MUST NOT be retained past the dispatch call (same contract as
/// the SPI event interfaces).
@FunctionalInterface
public interface SnapshotEventSource {

    /// Returns a flyweight `SnapshotEvent` for the given instrument, or `null`
    /// if the depth cache has no entry.
    ///
    /// @param instrumentId the instrument to snapshot
    /// @return a snapshot event, or `null` on miss
    @Nullable SnapshotEvent snapshotFor(int instrumentId);
}
