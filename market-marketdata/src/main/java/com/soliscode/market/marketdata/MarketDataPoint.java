/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

/// Record carrying all data needed for a single time-series write.
///
/// @param instrumentId the instrument identity
/// @param timestampNanos capture timestamp in nanoseconds
/// @param bidCount number of valid bid levels
/// @param askCount number of valid ask levels
/// @param bidPrices bid price array (scaled longs)
/// @param bidQtys bid quantity array
/// @param askPrices ask price array (scaled longs)
/// @param askQtys ask quantity array
/// @param lastPx last trade price (scaled long)
/// @param lastQty last trade quantity
/// @param tradingStatus current trading status code
/// @param highPx session high price (scaled long)
/// @param lowPx session low price (scaled long)
/// @param openPx session opening price (scaled long)
/// @param closePx session closing price (scaled long)
/// @param totalVolume cumulative session volume
@SuppressWarnings("ArrayRecordComponent") // intentional: zero-allocation snapshot for sink batching
public record MarketDataPoint(
    long instrumentId,
    long timestampNanos,
    int bidCount,
    int askCount,
    long[] bidPrices,
    long[] bidQtys,
    long[] askPrices,
    long[] askQtys,
    long lastPx,
    long lastQty,
    int tradingStatus,
    long highPx,
    long lowPx,
    long openPx,
    long closePx,
    long totalVolume
) {}
