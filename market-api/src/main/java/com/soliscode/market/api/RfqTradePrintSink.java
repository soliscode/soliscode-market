/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// T-0307 (Feature 011 Rule MD-1, ADR 049): where the RFQ engine tells market data of each RFQ
/// trade, once, live. `market-app` wires it to a single-producer channel the market-data event pump
/// drains, where the pump runs in the engine's process.
///
/// Thread safety: called on the RFQ engine thread only (one producer); must not block or allocate.
@FunctionalInterface
public interface RfqTradePrintSink {

    /// Nowhere: the sink of a process without market data.
    RfqTradePrintSink NONE = (instrumentId, tradeId, price, quantity, aggressorIsBuy, executionTimeNanos) -> true;

    /// Offers a trade for printing.
    ///
    /// @param instrumentId       the instrument that traded
    /// @param tradeId            the RFQ trade id
    /// @param price              the price (`PriceScale`)
    /// @param quantity           the quantity
    /// @param aggressorIsBuy     `true` if the requester bought
    /// @param executionTimeNanos the venue time of the trade, epoch nanoseconds
    /// @return `false` if the print was dropped (the channel was full)
    boolean offer(int instrumentId, long tradeId, long price, long quantity, boolean aggressorIsBuy,
            long executionTimeNanos);
}
