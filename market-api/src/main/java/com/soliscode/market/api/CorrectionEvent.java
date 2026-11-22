/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Typed correction event surfaced by EodEventSource. Feature 029.
///
/// @param seqNo sequence number of this correction event
/// @param fillSeqNo sequence number of the original fill being corrected
/// @param accountId account that held the fill
/// @param instrumentId instrument of the corrected fill
/// @param side order side (buy/sell) of the corrected fill
/// @param originalFillPrice original fill price (fixed-point x 10,000)
/// @param originalFillQuantity original fill quantity
/// @param correctedFillPrice corrected fill price (fixed-point x 10,000)
/// @param correctedFillQuantity corrected fill quantity
public record CorrectionEvent(
        long seqNo,
        long fillSeqNo,
        int accountId,
        int instrumentId,
        int side,
        long originalFillPrice,
        long originalFillQuantity,
        long correctedFillPrice,
        long correctedFillQuantity
) {}
