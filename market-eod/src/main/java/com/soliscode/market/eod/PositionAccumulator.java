/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eod;

/// Mutable value object held in SettlementPositionAccumulator for one (accountId, instrumentId) pair.
///
/// No allocation after initial construction.
///
/// Thread safety: single-threaded; owned by SettlementPositionAccumulator.
class PositionAccumulator {

    long longQty;
    long shortQty;
    int settledFillCount;

    long netQty()     { return longQty - shortQty; }
    long grossTraded(){ return longQty + shortQty; }

    void reset() {
        longQty = 0;
        shortQty = 0;
        settledFillCount = 0;
    }
}
