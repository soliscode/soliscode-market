/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import org.jspecify.annotations.NullMarked;

/// Typed fill event surfaced by EodEventSource. Used by EodProcessor to accumulate settlement
/// positions. Feature 029.
///
/// @param seqNo sequence number of this fill event
/// @param orderId order ID that generated the fill
/// @param accountId account that owns the order
/// @param instrumentId instrument of the fill
/// @param side order side (buy/sell)
/// @param fillPrice fill price (fixed-point at `PriceScale.UNIT` (× 10⁹))
/// @param fillQuantity fill quantity
/// @param executionDateYYYYMMDD execution date as a long in `YYYYMMDD` format
@NullMarked
public record FillEvent(
        long seqNo,
        long orderId,
        int accountId,
        int instrumentId,
        int side,
        long fillPrice,
        long fillQuantity,
        long executionDateYYYYMMDD
) {}
