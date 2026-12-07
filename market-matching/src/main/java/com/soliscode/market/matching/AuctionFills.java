/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import com.soliscode.market.api.AuctionResult;
import com.soliscode.market.api.ExecType;

/// Applies the fills of an auction uncross for an [InstrumentProcessor] (T-0229, T-0234).
///
/// Each fill pair is a trade like any other:
///
///   - it is recorded with the engine ([ClobMatchingEngine#recordAuctionTrade]): a fill id, the
///     bustable-fill index, a market-data trade print, the last trade price;
///   - each of its two orders is updated through the order manager
///     ([OrderManager#applyAuctionFill]): book entry, cumulative and open quantity;
///   - each order's participant gets a fill event carrying the fill id and the order's true
///     quantities, `PARTIAL_FILL` while any quantity remains open.
///
/// Thread safety: stateless; called on the processor's matching thread.
final class AuctionFills {

    private AuctionFills() {
    }

    /// Applies every fill pair of `result`.
    ///
    /// @param processor the instrument's processor
    /// @param result the uncross result
    static void apply(final InstrumentProcessor processor, final AuctionResult result) {
        ClobMatchingEngine engine = processor.matchingEngine;
        ClobMatchingEngine.MutableMatchingEventImpl event = new ClobMatchingEngine.MutableMatchingEventImpl();
        long price = result.executionPrice();
        for (int i = 0; i < result.fillCount(); i++) {
            long buy = result.buyOrderId(i);
            long sell = result.sellOrderId(i);
            long qty = result.fillQuantity(i);
            long fillId = engine.recordAuctionTrade(buy, sell, price, qty);
            route(processor, event, buy, qty, price, fillId, engine.bids());
            route(processor, event, sell, qty, price, fillId, engine.asks());
        }
    }

    private static void route(final InstrumentProcessor processor,
            final ClobMatchingEngine.MutableMatchingEventImpl event, final long orderId, final long qty,
            final long price, final long fillId, final OrderBook book) {
        OrderManager orders = processor.orderManager;
        OrderState state = orders.getState(orderId);
        int side = state != null ? state.side() : 0;
        int accountId = state != null ? state.accountId() : 0;
        int sessionId = state != null ? state.sessionId() : 0;
        long leaves = orders.applyAuctionFill(orderId, qty, book, processor.matchingEngine.orderEntryPool(),
                processor.matchingEngine.clock().nanos());
        event.reset();
        if (state != null) {
            // T-0606: read before anything below can reuse the released state (applyAuctionFill keeps it
            // until the next claim, which nothing here makes).
            event.order(state.clOrdIdBytes(), state.clOrdIdLength(), state.execInstFlags(), state.firmId());
        }
        event.eventType(1)
                .orderId(orderId)
                .execType(leaves > 0 ? ExecType.PARTIAL_FILL.wireValue() : ExecType.FILL.wireValue())
                .fillPrice(price)
                .fillQuantity(qty)
                .leavesQuantity(leaves)
                .cumulativeQuantity(orders.lastAuctionFillCumQty())
                .eventSeqNo(0)
                .receiptTimestampNs(0)
                .executionTimestampNs(processor.matchingEngine.clock().epochNanos()) // T-0606: epoch time
                .fillId(fillId)
                .sessionId(sessionId) // T-0522
                .attribution(0, side, accountId); // T-0271
        processor.routeEvent(event);
    }
}
