/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.List;

import com.soliscode.market.api.MatchingEvent;

/// Factory for creating `ClobMatchingEngine` instances with test-appropriate configuration.
public final class EngineFixtures {

    private static final int MAX_PRICE_LEVELS = 256;
    private static final int MAX_ORDERS = 1024;
    private static final int MAX_DEQUES = 512;

    private EngineFixtures() {}

    /// An engine whose book can hold only `maxLevels` price levels across both sides (T-0222).
    ///
    /// @param maxLevels the instrument's price-level limit
    /// @return the engine
    public static ClobMatchingEngine engineWithLevelLimit(final int maxLevels) {
        OrderEntryPool pool = new OrderEntryPool(MAX_ORDERS);
        ArrayDequePool<OrderEntry> dequePool = new ArrayDequePool<>(maxLevels, 8);
        return new ClobMatchingEngine(
                MAX_PRICE_LEVELS,
                8,
                CancelReplacePriority.PRESERVE_ON_DECREASE,
                IcebergPriorityMode.DISPLAY_FIRST,
                IcebergDisplayChangePriority.RESET,
                IcebergHiddenChangePriority.PRESERVE,
                SelfMatchPrevention.NONE,
                SelfMatchPreventionKey.ACCOUNT,
                MarketOrderNoLiquidity.CANCEL,
                MarketOrderPriceProtection.NONE,
                0,
                CollarReference.LAST_TRADE,
                pool,
                dequePool
        );
    }

    public static ClobMatchingEngine defaultEngine() {
        OrderEntryPool pool = new OrderEntryPool(MAX_ORDERS);
        ArrayDequePool<OrderEntry> dequePool = new ArrayDequePool<>(MAX_DEQUES, 8);
        return new ClobMatchingEngine(
                MAX_PRICE_LEVELS,
                8,
                CancelReplacePriority.PRESERVE_ON_DECREASE,
                IcebergPriorityMode.DISPLAY_FIRST,
                IcebergDisplayChangePriority.RESET,
                IcebergHiddenChangePriority.PRESERVE,
                SelfMatchPrevention.NONE,
                SelfMatchPreventionKey.ACCOUNT,
                MarketOrderNoLiquidity.CANCEL,
                MarketOrderPriceProtection.NONE,
                0,
                CollarReference.LAST_TRADE,
                pool,
                dequePool
        );
    }

    public static ClobMatchingEngine engineWithSmp(final SelfMatchPrevention mode, final SelfMatchPreventionKey key) {
        OrderEntryPool pool = new OrderEntryPool(MAX_ORDERS);
        ArrayDequePool<OrderEntry> dequePool = new ArrayDequePool<>(MAX_DEQUES, 8);
        return new ClobMatchingEngine(
                MAX_PRICE_LEVELS, 8,
                CancelReplacePriority.PRESERVE_ON_DECREASE,
                IcebergPriorityMode.DISPLAY_FIRST,
                IcebergDisplayChangePriority.RESET,
                IcebergHiddenChangePriority.PRESERVE,
                mode, key,
                MarketOrderNoLiquidity.CANCEL,
                MarketOrderPriceProtection.NONE, 0,
                CollarReference.LAST_TRADE,
                pool, dequePool
        );
    }

    public static ClobMatchingEngine engineWithCancelReplacePriority(final CancelReplacePriority mode) {
        OrderEntryPool pool = new OrderEntryPool(MAX_ORDERS);
        ArrayDequePool<OrderEntry> dequePool = new ArrayDequePool<>(MAX_DEQUES, 8);
        return new ClobMatchingEngine(
                MAX_PRICE_LEVELS, 8,
                mode,
                IcebergPriorityMode.DISPLAY_FIRST,
                IcebergDisplayChangePriority.RESET,
                IcebergHiddenChangePriority.PRESERVE,
                SelfMatchPrevention.NONE, SelfMatchPreventionKey.ACCOUNT,
                MarketOrderNoLiquidity.CANCEL,
                MarketOrderPriceProtection.NONE, 0,
                CollarReference.LAST_TRADE,
                pool, dequePool
        );
    }

    public static ClobMatchingEngine engineWithNoLiquidity(final MarketOrderNoLiquidity mode) {
        OrderEntryPool pool = new OrderEntryPool(MAX_ORDERS);
        ArrayDequePool<OrderEntry> dequePool = new ArrayDequePool<>(MAX_DEQUES, 8);
        return new ClobMatchingEngine(
                MAX_PRICE_LEVELS, 8,
                CancelReplacePriority.PRESERVE_ON_DECREASE,
                IcebergPriorityMode.DISPLAY_FIRST,
                IcebergDisplayChangePriority.RESET,
                IcebergHiddenChangePriority.PRESERVE,
                SelfMatchPrevention.NONE, SelfMatchPreventionKey.ACCOUNT,
                mode,
                MarketOrderPriceProtection.NONE, 0,
                CollarReference.LAST_TRADE,
                pool, dequePool
        );
    }

    public static ClobMatchingEngine engineWithCollar(
            final MarketOrderPriceProtection protection, final int collarWidthBps, final CollarReference collarRef) {
        OrderEntryPool pool = new OrderEntryPool(MAX_ORDERS);
        ArrayDequePool<OrderEntry> dequePool = new ArrayDequePool<>(MAX_DEQUES, 8);
        return new ClobMatchingEngine(
                MAX_PRICE_LEVELS, 8,
                CancelReplacePriority.PRESERVE_ON_DECREASE,
                IcebergPriorityMode.DISPLAY_FIRST,
                IcebergDisplayChangePriority.RESET,
                IcebergHiddenChangePriority.PRESERVE,
                SelfMatchPrevention.NONE, SelfMatchPreventionKey.ACCOUNT,
                MarketOrderNoLiquidity.CANCEL,
                protection, collarWidthBps,
                collarRef,
                pool, dequePool
        );
    }

    public static ClobMatchingEngine engineWithIcebergMode(final IcebergPriorityMode mode) {
        OrderEntryPool pool = new OrderEntryPool(MAX_ORDERS);
        ArrayDequePool<OrderEntry> dequePool = new ArrayDequePool<>(MAX_DEQUES, 8);
        return new ClobMatchingEngine(
                MAX_PRICE_LEVELS, 8,
                CancelReplacePriority.PRESERVE_ON_DECREASE,
                mode,
                IcebergDisplayChangePriority.RESET,
                IcebergHiddenChangePriority.PRESERVE,
                SelfMatchPrevention.NONE, SelfMatchPreventionKey.ACCOUNT,
                MarketOrderNoLiquidity.CANCEL,
                MarketOrderPriceProtection.NONE, 0,
                CollarReference.LAST_TRADE,
                pool, dequePool
        );
    }

    /// Submits a limit buy and asserts it rests on the book without producing
    /// any matching events. The engine emits no events for a non-crossing rest;
    /// the New ack would be emitted by `OrderManager` in production. We
    /// therefore verify the order ended up on the book rather than checking the
    /// event stream.
    public static void restLimitBid(final ClobMatchingEngine engine, final long orderId, final long price,
                                    final long qty) {
        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.limitBuy(orderId, price, qty));
        if (!events.isEmpty()) {
            throw new AssertionError(
                "Expected no events when resting bid orderId=" + orderId
                + " but got: " + events.stream().map(e -> "execType=" + e.execType()).toList());
        }
        if (engine.bids().bestPrice() == Long.MIN_VALUE) {
            throw new AssertionError("Expected bid to rest at price=" + price
                + " but bids are empty");
        }
    }

    /// Submits a limit sell and asserts it rests on the book. See
    /// `.restLimitBid` for the rationale.
    public static void restLimitAsk(final ClobMatchingEngine engine, final long orderId, final long price,
                                    final long qty) {
        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.limitSell(orderId, price, qty));
        if (!events.isEmpty()) {
            throw new AssertionError(
                "Expected no events when resting ask orderId=" + orderId
                + " but got: " + events.stream().map(e -> "execType=" + e.execType()).toList());
        }
        if (engine.asks().bestPrice() == Long.MIN_VALUE) {
            throw new AssertionError("Expected ask to rest at price=" + price
                + " but asks are empty");
        }
    }
}
