/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Typed bust event surfaced by EodEventSource. Feature 029.
///
/// @param seqNo sequence number of this bust event
/// @param fillSeqNo sequence number of the original fill being busted
/// @param accountId account that held the fill
/// @param instrumentId instrument of the busted fill
/// @param side order side (buy/sell) of the busted fill
/// @param fillPrice price of the busted fill (fixed-point x 10,000)
/// @param fillQuantity quantity of the busted fill
public record BustEvent(
        long seqNo,
        long fillSeqNo,
        int accountId,
        int instrumentId,
        int side,
        long fillPrice,
        long fillQuantity
) {}
