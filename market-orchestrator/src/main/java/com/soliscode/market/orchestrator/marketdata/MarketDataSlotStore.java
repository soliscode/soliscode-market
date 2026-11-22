/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.marketdata;

import java.util.Map;
import java.util.Optional;

/// T-0266: the market-data layer's slot bindings, per region.
public interface MarketDataSlotStore {

    /// A binding with the etcd revision it was read at.
    ///
    /// @param binding the binding
    /// @param modRevision its key's modification revision
    record BindingWithRevision(MarketDataSlotBinding binding, long modRevision) {
    }

    /// Every slot's binding.
    ///
    /// @param region the region
    /// @return the bindings, by slot
    Map<Integer, BindingWithRevision> readAll(String region);

    /// Writes a slot's binding if its key is still at `expectedModRevision` (0: absent).
    ///
    /// @param region the region
    /// @param next the binding
    /// @param expectedModRevision the revision it was read at
    /// @return the new revision, or empty if another write came first
    Optional<Long> compareAndWrite(String region, MarketDataSlotBinding next, long expectedModRevision);

    /// Removes a slot's binding (the slot no longer exists).
    ///
    /// @param region the region
    /// @param slot the slot
    void delete(String region, int slot);
}
