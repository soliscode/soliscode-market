/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

/// Interface for persisting and loading per-instrument reference prices across restarts.
///
/// Selected by `market.session.reference-price.store-type` (`NONE`, `FILE`,
/// `JDBC`). Called at startup (`.loadInto`) and at market close / graceful shutdown
/// (`.persist`).
public interface ReferencePriceStore {

    /// Loads persisted reference prices into the given cache.
    /// Called once from the startup thread before session threads start.
    ///
    /// @param cache the cache to populate
    void loadInto(LastTradePriceCache cache);

    /// Persists the current reference prices from the given cache.
    /// Called at market close and graceful shutdown.
    ///
    /// @param cache the cache to persist
    void persist(LastTradePriceCache cache);
}
