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

/// Tests for `AuctionManager.runAuction` in opening-auction mode (Feature 016).
///
/// Drives an `AuctionManager` wired with the production
/// `MaxVolumeAuctionStrategy` and a real pair of `OrderBook` instances,
/// places resting bids and asks at staged price levels, then asserts the
/// `AuctionResult` the manager returns. Opening auctions must NOT mutate
/// the `ClosingPriceStore` (closing-price recording is gated by the
/// `isClosingAuction` parameter).
@Tag("unit")
class AuctionManagerOpeningAuctionTest {

    private static final int INSTRUMENT_ID = 7;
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

    // ----- AC-MP-7: opening uncrossing produces fills at the max-volume price -----

    @Test
    @DisplayName("should uncross at max volume price when single crossing price level")
    void shouldUncrossAtMaxVolumePriceWhenSingleCrossingPriceLevel() {
        placeBid(10_000L, 100L);
        placeAsk(10_000L, 100L);

        AuctionResult result = auctionManager.runAuction(bids, asks, 0L, /* isClosingAuction = */ false);

        assertThat(result.hasCrossing()).isTrue();
        assertThat(result.executionPrice()).isEqualTo(10_000L);
        assertThat(result.matchedQuantity()).isEqualTo(100L);
        assertThat(result.fillCount()).isEqualTo(1);
        assertThat(result.fillQuantity(0)).isEqualTo(100L);
    }

    @Test
    @DisplayName("should return no crossing when best bid below best ask")
    void shouldReturnNoCrossingWhenBestBidBelowBestAsk() {
        placeBid(9_900L, 50L);
        placeAsk(10_100L, 50L);

        AuctionResult result = auctionManager.runAuction(bids, asks, 0L, false);

        assertThat(result.hasCrossing()).isFalse();
        assertThat(result.matchedQuantity()).isZero();
        assertThat(result.fillCount()).isZero();
    }

    @Test
    @DisplayName("should pick price maximising executable volume when multiple crossing levels")
    void shouldPickPriceMaximisingExecutableVolumeWhenMultipleCrossingLevels() {
        // Bid ladder
        placeBid(10_200L, 30L);
        placeBid(10_100L, 40L);
        placeBid(10_000L, 50L);
        // Ask ladder
        placeAsk(9_900L,  20L);
        placeAsk(10_000L, 60L);
        placeAsk(10_100L, 50L);

        /// At 10_000: cum bid = 30+40+50 = 120, cum ask = 20+60 = 80 => vol 80
        /// At 10_100: cum bid = 30+40    = 70,  cum ask = 20+60+50 = 130 => vol 70
        /// At 10_200: cum bid = 30,            cum ask = 20+60+50 = 130 => vol 30
        /// At  9_900: cum bid = 30+40+50 = 120, cum ask = 20         => vol 20
        /// Max volume = 80 at 10_000
        AuctionResult result = auctionManager.runAuction(bids, asks, 0L, false);

        assertThat(result.hasCrossing()).isTrue();
        assertThat(result.executionPrice()).isEqualTo(10_000L);
        assertThat(result.matchedQuantity()).isEqualTo(80L);
    }

    @Test
    @DisplayName("should use reference price tie break when volume is equal")
    void shouldUseReferencePriceTieBreakWhenVolumeIsEqual() {
        // Build a scenario where two prices both yield the same executable volume.
        placeBid(10_100L, 50L);
        placeBid(10_000L, 50L);
        placeAsk(10_000L, 50L);
        placeAsk(10_100L, 50L);

        /// Both 10_000 and 10_100 should yield volume 50.
        /// Reference price = 10_000 picks 10_000.
        AuctionResult result = auctionManager.runAuction(bids, asks, 10_000L, false);

        assertThat(result.hasCrossing()).isTrue();
        assertThat(result.executionPrice()).isEqualTo(10_000L);
    }

    @Test
    @DisplayName("should not update closing price store when is closing auction false")
    void shouldNotUpdateClosingPriceStoreWhenIsClosingAuctionFalse() {
        placeBid(10_000L, 100L);
        placeAsk(10_000L, 100L);

        AuctionResult result = auctionManager.runAuction(bids, asks, 0L, /* isClosingAuction = */ false);

        assertThat(result.hasCrossing()).isTrue();
        assertThat(closingPriceStore.get(INSTRUMENT_ID))
                .as("opening auction must NOT write to ClosingPriceStore")
                .isZero();
    }

    @Test
    @DisplayName("should return no crossing when both sides empty")
    void shouldReturnNoCrossingWhenBothSidesEmpty() {
        AuctionResult result = auctionManager.runAuction(bids, asks, 0L, false);

        assertThat(result.hasCrossing()).isFalse();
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
