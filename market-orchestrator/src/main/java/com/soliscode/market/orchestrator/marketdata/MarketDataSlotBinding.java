/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.marketdata;

/// T-0266: which market-data process holds a slot of the market-data layer, written by the
/// coordinator in etcd at `<prefix><region>/slots/<slot>` and followed by every market-data process
/// (the venue's `MarketDataSlots`, which reads `process` only).
///
/// @param slot the slot
/// @param process the number of the process that holds it
/// @param pid the process's OS pid when it was bound, so that a restart is seen as a loss; 0 if
///   not known
/// @param boundAtEpochMillis when the binding was written
/// @param boundBy the operator, or the policy, that wrote it
public record MarketDataSlotBinding(int slot, int process, long pid, long boundAtEpochMillis, String boundBy) {

    /// Validates the fields.
    public MarketDataSlotBinding {
        if (slot < 0) {
            throw new IllegalArgumentException("slot must not be negative: " + slot);
        }
        if (process < 0) {
            throw new IllegalArgumentException("process must not be negative: " + process);
        }
        if (boundBy == null || boundBy.isBlank()) {
            throw new IllegalArgumentException("boundBy required");
        }
    }
}
