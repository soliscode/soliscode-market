/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.Objects;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.AuctionResult;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for `AuctionManager.runAuction` in closing-auction mode (Feature 016).
///
/// The closing-auction code path differs from the opening-auction path in
/// exactly one respect: when the strategy reports a crossing, the manager
/// writes the execution price into the `ClosingPriceStore` for the
/// managed instrument. These tests assert both the `AuctionResult`
/// shape and the side effect on the store.
@Tag("unit")
class AuctionManagerClosingAuctionTest {

    private static final int INSTRUMENT_ID = 3;
    private static final int MAX_LEVELS = 32;

    private OrderEntryPool entryPool;
    private OrderBook bids;
    private OrderBook asks;
    private ClosingPriceStore closingPriceStore;
    private AuctionManager auctionManager;
    private long nextOrderId;

    @BeforeEach
    void setUp() {
        entryPool = new OrderEntryPool(64);
        @SuppressWarnings("unchecked")
        ArrayDequePool<OrderEntry> bidDequePool = new ArrayDequePool<>(MAX_LEVELS, 4);
        @SuppressWarnings("unchecked")
        ArrayDequePool<OrderEntry> askDequePool = new ArrayDequePool<>(MAX_LEVELS, 4);
        bids = new OrderBook(MAX_LEVELS, bidDequePool, /* invertedKeys = */ true);
        asks = new OrderBook(MAX_LEVELS, askDequePool, /* invertedKeys = */ false);
        closingPriceStore = new ClosingPriceStore(16);
        auctionManager = new AuctionManager(
                MaxVolumeAuctionStrategy.INSTANCE, closingPriceStore, INSTRUMENT_ID);
        nextOrderId = 1L;
    }

    // ----- AC-MP-9: closing uncrossing publishes the execution price -----

    @Test
    @DisplayName("should write execution price to closing price store when crossing")
    void shouldWriteExecutionPriceToClosingPriceStoreWhenCrossing() {
        placeBid(10_500L, 200L);
        placeAsk(10_500L, 200L);

        AuctionResult result = auctionManager.runAuction(
                bids, asks, /* referencePrice = */ 0L, /* isClosingAuction = */ true);

        assertThat(result.hasCrossing()).isTrue();
        assertThat(result.executionPrice()).isEqualTo(10_500L);
        assertThat(closingPriceStore.get(INSTRUMENT_ID)).isEqualTo(10_500L);
    }

    @Test
    @DisplayName("should leave closing price store unchanged when no crossing")
    void shouldLeaveClosingPriceStoreUnchangedWhenNoCrossing() {
        // Pre-load store with a stale price; no-crossing must not overwrite it.
        closingPriceStore.set(INSTRUMENT_ID, 9_000L);
        placeBid(9_900L, 50L);
        placeAsk(10_100L, 50L);

        AuctionResult result = auctionManager.runAuction(bids, asks, 0L, true);

        assertThat(result.hasCrossing()).isFalse();
        assertThat(closingPriceStore.get(INSTRUMENT_ID)).isEqualTo(9_000L);
    }

    // ----- Imbalance handling: surplus on one side does not block uncrossing -----

    @Test
    @DisplayName("should uncross at matchable quantity when buy imbalance")
    void shouldUncrossAtMatchableQuantityWhenBuyImbalance() {
        // 300 buy interest vs 100 ask interest at the same price.
        placeBid(10_000L, 300L);
        placeAsk(10_000L, 100L);

        AuctionResult result = auctionManager.runAuction(bids, asks, 0L, true);

        assertThat(result.hasCrossing()).isTrue();
        assertThat(result.executionPrice()).isEqualTo(10_000L);
        assertThat(result.matchedQuantity())
                .as("matched volume must equal the smaller side")
                .isEqualTo(100L);
        assertThat(closingPriceStore.get(INSTRUMENT_ID)).isEqualTo(10_000L);
    }

    @Test
    @DisplayName("should uncross at matchable quantity when sell imbalance")
    void shouldUncrossAtMatchableQuantityWhenSellImbalance() {
        placeBid(10_000L, 75L);
        placeAsk(10_000L, 250L);

        AuctionResult result = auctionManager.runAuction(bids, asks, 0L, true);

        assertThat(result.hasCrossing()).isTrue();
        assertThat(result.executionPrice()).isEqualTo(10_000L);
        assertThat(result.matchedQuantity()).isEqualTo(75L);
        assertThat(closingPriceStore.get(INSTRUMENT_ID)).isEqualTo(10_000L);
    }

    // -------------------------------------------------------------------------

    private void placeBid(final long price, final long qty) {
        OrderEntry e = Objects.requireNonNull(entryPool.claim());
        e.orderId(nextOrderId++).price(price).quantity(qty).accountId(1).firmId(1);
        bids.insert(e);
    }

    private void placeAsk(final long price, final long qty) {
        OrderEntry e = Objects.requireNonNull(entryPool.claim());
        e.orderId(nextOrderId++).price(price).quantity(qty).accountId(1).firmId(1);
        asks.insert(e);
    }
}
