package com.soliscode.market.matching;

import java.util.Objects;

import org.junit.jupiter.api.BeforeEach;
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
    void should_beEmpty_afterConstruction() {
        OrderBook book = bidBook();
        assertThat(book.isEmpty()).isTrue();
        assertThat(book.orderCount()).isEqualTo(0);
    }

    @Test
    void should_insertAndPeekBest_bid() {
        OrderBook book = bidBook();
        book.insert(entry(1L, 10000L, 100L));
        assertThat(book.isEmpty()).isFalse();
        assertThat(book.peekBest()).isNotNull();
        assertThat(Objects.requireNonNull(book.peekBest()).orderId()).isEqualTo(1L);
    }

    @Test
    void should_insertAndPeekBest_ask() {
        OrderBook book = askBook();
        book.insert(entry(1L, 10000L, 100L));
        assertThat(Objects.requireNonNull(book.peekBest()).orderId()).isEqualTo(1L);
    }

    @Test
    void should_returnBestBidAsHighestPrice() {
        OrderBook book = bidBook();
        book.insert(entry(1L, 9900L, 100L));
        book.insert(entry(2L, 10000L, 100L));
        book.insert(entry(3L, 9800L, 100L));
        assertThat(book.bestPrice()).isEqualTo(10000L);
    }

    @Test
    void should_returnBestAskAsLowestPrice() {
        OrderBook book = askBook();
        book.insert(entry(1L, 10200L, 100L));
        book.insert(entry(2L, 10000L, 100L));
        book.insert(entry(3L, 10100L, 100L));
        assertThat(book.bestPrice()).isEqualTo(10000L);
    }

    @Test
    void should_maintainFifoWithinPriceLevel() {
        OrderBook book = bidBook();
        book.insert(entry(1L, 10000L, 100L));
        book.insert(entry(2L, 10000L, 100L));
        book.insert(entry(3L, 10000L, 100L));

        assertThat(Objects.requireNonNull(book.pollBest()).orderId()).isEqualTo(1L);
        assertThat(Objects.requireNonNull(book.pollBest()).orderId()).isEqualTo(2L);
        assertThat(Objects.requireNonNull(book.pollBest()).orderId()).isEqualTo(3L);
    }

    @Test
    void should_removeSpecificOrder() {
        OrderBook book = bidBook();
        book.insert(entry(1L, 10000L, 100L));
        book.insert(entry(2L, 10000L, 100L));

        OrderEntry removed = Objects.requireNonNull(book.remove(1L, 10000L));
        assertThat(removed).isNotNull();
        assertThat(removed.orderId()).isEqualTo(1L);
        assertThat(Objects.requireNonNull(book.peekBest()).orderId()).isEqualTo(2L);
    }

    @Test
    void should_returnNullOnRemoveUnknown() {
        OrderBook book = bidBook();
        book.insert(entry(1L, 10000L, 100L));
        assertThat(book.remove(999L, 10000L)).isNull();
    }

    @Test
    void should_returnNullPeekBest_whenEmpty() {
        assertThat(bidBook().peekBest()).isNull();
    }

    @Test
    void should_returnNullPollBest_whenEmpty() {
        assertThat(bidBook().pollBest()).isNull();
    }

    @Test
    void should_returnMinValueBestPrice_whenEmpty() {
        assertThat(bidBook().bestPrice()).isEqualTo(Long.MIN_VALUE);
    }

    @Test
    void should_reportCorrectOrderCount() {
        OrderBook book = askBook();
        book.insert(entry(1L, 10000L, 100L));
        book.insert(entry(2L, 10100L, 100L));
        book.insert(entry(3L, 10000L, 100L));
        assertThat(book.orderCount()).isEqualTo(3);
    }

    @Test
    void should_removeLevelWhenEmpty() {
        OrderBook book = bidBook();
        book.insert(entry(1L, 10000L, 100L));
        book.pollBest();
        assertThat(book.isEmpty()).isTrue();
    }

    @Test
    void should_fillDepthSnapshot_bids() {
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
    void should_fillDepthSnapshot_asks() {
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
    void should_limitDepthSnapshotToRequestedDepth() {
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
    void should_returnDequeToPool_when_priceLevelBecomesEmpty() {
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
    void should_preservePartialLevel_when_onlyOneOrderOfManyRemoved() {
        OrderBook book = bidBook();
        book.insert(entry(1L, 10000L, 100L));
        book.insert(entry(2L, 10000L, 200L));
        book.insert(entry(3L, 10000L, 300L));

        book.remove(2L, 10000L);

        assertThat(book.orderCount()).isEqualTo(2);
        assertThat(Objects.requireNonNull(book.peekBest()).orderId()).isEqualTo(1L);
    }

    @Test
    void should_reuseLevel_when_samePriceReinserted() {
        OrderBook book = askBook();
        book.insert(entry(1L, 10000L, 100L));
        book.pollBest();
        assertThat(book.isEmpty()).isTrue();

        book.insert(entry(2L, 10000L, 200L));
        assertThat(book.isEmpty()).isFalse();
        assertThat(Objects.requireNonNull(book.peekBest()).orderId()).isEqualTo(2L);
    }

    @Test
    void should_snapshotEmptyBook_when_depthSnapshotCalledOnEmptyBook() {
        OrderBook book = bidBook();
        long[] prices = new long[5];
        long[] quantities = new long[5];
        int count = book.depthSnapshot(5, prices, quantities);
        assertThat(count).isEqualTo(0);
    }

    @Test
    void should_forEachLevel_iterateAllLevels() {
        OrderBook book = askBook();
        book.insert(entry(1L, 10000L, 100L));
        book.insert(entry(2L, 10100L, 200L));
        book.insert(entry(3L, 10200L, 300L));

        int[] levelCount = {0};
        book.forEachLevel((key, deque) -> levelCount[0]++);
        assertThat(levelCount[0]).isEqualTo(3);
    }

    @Test
    void should_returnLevelsMap() {
        OrderBook book = askBook();
        book.insert(entry(1L, 10000L, 100L));
        assertThat(book.levels()).isNotNull();
        assertThat(book.levels().size()).isEqualTo(1);
    }
}
