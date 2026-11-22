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

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class OrderBookTest {

    private ArrayDequePool<OrderEntry> dequePool;

    @BeforeEach
    void setUp() {
        dequePool = new ArrayDequePool<>(64, 8);
    }

    private OrderBook bidBook() {
        return new OrderBook(64, dequePool, true);
    }

    private OrderBook askBook() {
        return new OrderBook(64, dequePool, false);
    }

    private OrderEntry entry(final long orderId, final long price, final long qty) {
        return new OrderEntry().orderId(orderId).price(price).quantity(qty).entryNanos(orderId);
    }

    @Test
    @DisplayName("should be empty after construction")
    void shouldBeEmptyAfterConstruction() {
        OrderBook book = bidBook();
        assertThat(book.isEmpty()).isTrue();
        assertThat(book.orderCount()).isEqualTo(0);
    }

    @Test
    @DisplayName("should insert and peek best bid")
    void shouldInsertAndPeekBestBid() {
        OrderBook book = bidBook();
        book.insert(entry(1L, 10000L, 100L));
        assertThat(book.isEmpty()).isFalse();
        assertThat(book.peekBest()).isNotNull();
        assertThat(Objects.requireNonNull(book.peekBest()).orderId()).isEqualTo(1L);
    }

    @Test
    @DisplayName("should insert and peek best ask")
    void shouldInsertAndPeekBestAsk() {
        OrderBook book = askBook();
        book.insert(entry(1L, 10000L, 100L));
        assertThat(Objects.requireNonNull(book.peekBest()).orderId()).isEqualTo(1L);
    }

    @Test
    @DisplayName("should return best bid as highest price")
    void shouldReturnBestBidAsHighestPrice() {
        OrderBook book = bidBook();
        book.insert(entry(1L, 9900L, 100L));
        book.insert(entry(2L, 10000L, 100L));
        book.insert(entry(3L, 9800L, 100L));
        assertThat(book.bestPrice()).isEqualTo(10000L);
    }

    @Test
    @DisplayName("should return best ask as lowest price")
    void shouldReturnBestAskAsLowestPrice() {
        OrderBook book = askBook();
        book.insert(entry(1L, 10200L, 100L));
        book.insert(entry(2L, 10000L, 100L));
        book.insert(entry(3L, 10100L, 100L));
        assertThat(book.bestPrice()).isEqualTo(10000L);
    }

    @Test
    @DisplayName("should maintain fifo within price level")
    void shouldMaintainFifoWithinPriceLevel() {
        OrderBook book = bidBook();
        book.insert(entry(1L, 10000L, 100L));
        book.insert(entry(2L, 10000L, 100L));
        book.insert(entry(3L, 10000L, 100L));

        assertThat(Objects.requireNonNull(book.pollBest()).orderId()).isEqualTo(1L);
        assertThat(Objects.requireNonNull(book.pollBest()).orderId()).isEqualTo(2L);
        assertThat(Objects.requireNonNull(book.pollBest()).orderId()).isEqualTo(3L);
    }

    @Test
    @DisplayName("should remove specific order")
    void shouldRemoveSpecificOrder() {
        OrderBook book = bidBook();
        book.insert(entry(1L, 10000L, 100L));
        book.insert(entry(2L, 10000L, 100L));

        OrderEntry removed = Objects.requireNonNull(book.remove(1L, 10000L));
        assertThat(removed).isNotNull();
        assertThat(removed.orderId()).isEqualTo(1L);
        assertThat(Objects.requireNonNull(book.peekBest()).orderId()).isEqualTo(2L);
    }

    @Test
    @DisplayName("should return null on remove unknown")
    void shouldReturnNullOnRemoveUnknown() {
        OrderBook book = bidBook();
        book.insert(entry(1L, 10000L, 100L));
        assertThat(book.remove(999L, 10000L)).isNull();
    }

    @Test
    @DisplayName("should return null peek best when empty")
    void shouldReturnNullPeekBestWhenEmpty() {
        assertThat(bidBook().peekBest()).isNull();
    }

    @Test
    @DisplayName("should return null poll best when empty")
    void shouldReturnNullPollBestWhenEmpty() {
        assertThat(bidBook().pollBest()).isNull();
    }

    @Test
    @DisplayName("should return min value best price when empty")
    void shouldReturnMinValueBestPriceWhenEmpty() {
        assertThat(bidBook().bestPrice()).isEqualTo(Long.MIN_VALUE);
    }

    @Test
    @DisplayName("should report correct order count")
    void shouldReportCorrectOrderCount() {
        OrderBook book = askBook();
        book.insert(entry(1L, 10000L, 100L));
        book.insert(entry(2L, 10100L, 100L));
        book.insert(entry(3L, 10000L, 100L));
        assertThat(book.orderCount()).isEqualTo(3);
    }

    @Test
    @DisplayName("should remove level when empty")
    void shouldRemoveLevelWhenEmpty() {
        OrderBook book = bidBook();
        book.insert(entry(1L, 10000L, 100L));
        book.pollBest();
        assertThat(book.isEmpty()).isTrue();
    }

    @Test
    @DisplayName("should fill depth snapshot bids")
    void shouldFillDepthSnapshotBids() {
        OrderBook book = bidBook();
        book.insert(entry(1L, 10000L, 100L));
        book.insert(entry(2L, 9900L, 200L));
        book.insert(entry(3L, 10000L, 50L));

        long[] prices = new long[5];
        long[] quantities = new long[5];
        int count = book.depthSnapshot(5, prices, quantities);

        assertThat(count).isEqualTo(2);
        assertThat(prices[0]).isEqualTo(10000L);
        assertThat(quantities[0]).isEqualTo(150L);  // 100 + 50
        assertThat(prices[1]).isEqualTo(9900L);
        assertThat(quantities[1]).isEqualTo(200L);
    }

    @Test
    @DisplayName("should fill depth snapshot asks")
    void shouldFillDepthSnapshotAsks() {
        OrderBook book = askBook();
        book.insert(entry(1L, 10000L, 100L));
        book.insert(entry(2L, 10100L, 200L));

        long[] prices = new long[5];
        long[] quantities = new long[5];
        int count = book.depthSnapshot(5, prices, quantities);

        assertThat(count).isEqualTo(2);
        assertThat(prices[0]).isEqualTo(10000L);
        assertThat(prices[1]).isEqualTo(10100L);
    }

    @Test
    @DisplayName("should limit depth snapshot to requested depth")
    void shouldLimitDepthSnapshotToRequestedDepth() {
        OrderBook book = askBook();
        book.insert(entry(1L, 10000L, 100L));
        book.insert(entry(2L, 10100L, 200L));
        book.insert(entry(3L, 10200L, 300L));

        long[] prices = new long[2];
        long[] quantities = new long[2];
        int count = book.depthSnapshot(2, prices, quantities);
        assertThat(count).isEqualTo(2);
    }

    // Additional OrderBook tests for Feature 001

    @Test
    @DisplayName("should return deque to pool when price level becomes empty")
    void shouldReturnDequeToPoolWhenPriceLevelBecomesEmpty() {
        ArrayDequePool<OrderEntry> localPool = new ArrayDequePool<>(64, 8);
        OrderBook book = new OrderBook(64, localPool, true);
        OrderEntry e = entry(1L, 10000L, 100L);
        book.insert(e);

        // Poll removes the entry and drains the level
        book.pollBest();
        assertThat(book.isEmpty()).isTrue();
        // Deque was returned to pool — we can claim another
        assertThat(localPool.claim()).isNotNull();
    }

    @Test
    @DisplayName("should preserve partial level when only one order of many removed")
    void shouldPreservePartialLevelWhenOnlyOneOrderOfManyRemoved() {
        OrderBook book = bidBook();
        book.insert(entry(1L, 10000L, 100L));
        book.insert(entry(2L, 10000L, 200L));
        book.insert(entry(3L, 10000L, 300L));

        book.remove(2L, 10000L);

        assertThat(book.orderCount()).isEqualTo(2);
        assertThat(Objects.requireNonNull(book.peekBest()).orderId()).isEqualTo(1L);
    }

    @Test
    @DisplayName("should reuse level when same price reinserted")
    void shouldReuseLevelWhenSamePriceReinserted() {
        OrderBook book = askBook();
        book.insert(entry(1L, 10000L, 100L));
        book.pollBest();
        assertThat(book.isEmpty()).isTrue();

        book.insert(entry(2L, 10000L, 200L));
        assertThat(book.isEmpty()).isFalse();
        assertThat(Objects.requireNonNull(book.peekBest()).orderId()).isEqualTo(2L);
    }

    @Test
    @DisplayName("should snapshot empty book when depth snapshot called on empty book")
    void shouldSnapshotEmptyBookWhenDepthSnapshotCalledOnEmptyBook() {
        OrderBook book = bidBook();
        long[] prices = new long[5];
        long[] quantities = new long[5];
        int count = book.depthSnapshot(5, prices, quantities);
        assertThat(count).isEqualTo(0);
    }

    @Test
    @DisplayName("should for each level iterate all levels")
    void shouldForEachLevelIterateAllLevels() {
        OrderBook book = askBook();
        book.insert(entry(1L, 10000L, 100L));
        book.insert(entry(2L, 10100L, 200L));
        book.insert(entry(3L, 10200L, 300L));

        int[] levelCount = {0};
        book.forEachLevel((key, deque) -> levelCount[0]++);
        assertThat(levelCount[0]).isEqualTo(3);
    }

    @Test
    @DisplayName("should return levels map")
    void shouldReturnLevelsMap() {
        OrderBook book = askBook();
        book.insert(entry(1L, 10000L, 100L));
        assertThat(book.levels()).isNotNull();
        assertThat(book.levels().size()).isEqualTo(1);
    }
}
