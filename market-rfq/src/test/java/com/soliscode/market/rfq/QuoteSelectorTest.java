/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.function.ToDoubleFunction;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Quote;
import com.soliscode.market.api.QuoteSelectionStrategy;
import com.soliscode.market.rfq.strategy.BestPriceAndSizeStrategy;
import com.soliscode.market.rfq.strategy.BestPriceStrategy;
import com.soliscode.market.rfq.strategy.WeightedStrategy;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class QuoteSelectorTest {

    private QuoteCollector prepareCollector(final int maxDealers) {
        return new QuoteCollector(maxDealers);
    }

    // --- AC-RFQ-25: Tradeable first, indicative appended ---

    @Test
    @DisplayName("should rank tradeable quotes by strategy")
    void shouldRankTradeableQuotesByStrategy() {
        QuoteSelector selector = new QuoteSelector(new BestPriceStrategy());
        QuoteCollector collector = prepareCollector(10);
        collector.addOrReplace(1, 100L, 10000L, 10200L, 50L, 1, 0L, true); // ask=10200
        collector.addOrReplace(2, 200L, 10000L, 10100L, 50L, 1, 0L, true); // ask=10100 (best for BUY)
        collector.addOrReplace(3, 300L, 10000L, 10300L, 50L, 1, 0L, true); // ask=10300

        List<Quote> ranked = selector.selectAndRank(collector, 0); // BUY
        assertThat(ranked).hasSize(3);
        assertThat(ranked.get(0).askPrice()).isEqualTo(10100L); // best ask first
    }

    @Test
    @DisplayName("should return empty when no tradeable quotes")
    void shouldReturnEmptyWhenNoTradeableQuotes() {
        QuoteSelector selector = new QuoteSelector(new BestPriceStrategy());
        QuoteCollector collector = prepareCollector(10);
        collector.addOrReplace(1, 100L, 10000L, 10100L, 50L, 0, 0L, true); // indicative only

        List<Quote> ranked = selector.selectAndRank(collector, 0);
        assertThat(ranked).isEmpty();
    }

    @Test
    @DisplayName("should handle single quote")
    void shouldHandleSingleQuote() {
        QuoteSelector selector = new QuoteSelector(new BestPriceStrategy());
        QuoteCollector collector = prepareCollector(10);
        collector.addOrReplace(1, 100L, 10000L, 10100L, 50L, 1, 0L, true);

        List<Quote> ranked = selector.selectAndRank(collector, 0);
        assertThat(ranked).hasSize(1);
    }

    @Test
    @DisplayName("should rank sell rfq by descending bid")
    void shouldRankSellRfqByDescendingBid() {
        QuoteSelector selector = new QuoteSelector(new BestPriceStrategy());
        QuoteCollector collector = prepareCollector(10);
        collector.addOrReplace(1, 100L, 10000L, 10100L, 50L, 1, 0L, true); // bid=10000
        collector.addOrReplace(2, 200L, 10200L, 10300L, 50L, 1, 0L, true); // bid=10200

        List<Quote> ranked = selector.selectAndRank(collector, 1); // SELL
        assertThat(ranked.get(0).bidPrice()).isEqualTo(10200L); // highest bid first
    }

    @Test
    @DisplayName("should exclude withdrawn quotes from ranking")
    void shouldExcludeWithdrawnQuotesFromRanking() {
        QuoteSelector selector = new QuoteSelector(new BestPriceStrategy());
        QuoteCollector collector = prepareCollector(10);
        collector.addOrReplace(1, 100L, 10000L, 10100L, 50L, 1, 0L, true);
        collector.addOrReplace(2, 200L, 10000L, 10050L, 50L, 1, 0L, true);
        collector.withdrawByDealer(2);

        List<Quote> ranked = selector.selectAndRank(collector, 0);
        assertThat(ranked).hasSize(1);
        assertThat(ranked.get(0).quoteId()).isEqualTo(100L);
    }

    // --- T-0309: the strategies sort in place without allocating; the order is unchanged ---

    /// A collector of `n` tradeable quotes with prices and sizes from a few values, so that many tie.
    private static QuoteCollector manyQuotes(final int n, final long seed) {
        Random random = new Random(seed);
        QuoteCollector collector = new QuoteCollector(n);
        for (int i = 0; i < n; i++) {
            long bid = 10_000L + random.nextInt(4) * 10L;
            long ask = 10_100L + random.nextInt(4) * 10L;
            collector.addOrReplace(i + 1, 1_000L + i, bid, ask, 10L + random.nextInt(3) * 10L, 1, 0L, true);
        }
        return collector;
    }

    /// The order before T-0309: `List.sort` (stable) with the comparator each strategy built per call.
    private static List<Long> reference(final QuoteCollector collector, final Comparator<Quote> order) {
        List<Quote> quotes = new ArrayList<>(collector.collectTradeableQuotes());
        quotes.sort(order);
        return quotes.stream().map(Quote::quoteId).toList();
    }

    private static List<Long> ranked(final QuoteSelectionStrategy strategy, final QuoteCollector collector,
                                     final int side, final long sizeCap) {
        return new QuoteSelector(strategy).selectAndRank(collector, side, sizeCap).stream().map(Quote::quoteId)
                .toList();
    }

    @Test
    @DisplayName("best price orders as before ties in list order both sides past tim sorts threshold")
    void bestPriceOrdersAsBeforeTiesInListOrderBothSidesPastTimSortsThreshold() {
        QuoteCollector collector = manyQuotes(100, 1L);
        assertThat(ranked(new BestPriceStrategy(), collector, 0, Long.MAX_VALUE))
                .isEqualTo(reference(collector, Comparator.comparingLong(Quote::askPrice)));
        assertThat(ranked(new BestPriceStrategy(), collector, 1, Long.MAX_VALUE))
                .isEqualTo(reference(collector, (a, b) -> Long.compare(b.bidPrice(), a.bidPrice())));
    }

    @Test
    @DisplayName("best price and size orders as before with the size cap ties in list order")
    void bestPriceAndSizeOrdersAsBeforeWithTheSizeCapTiesInListOrder() {
        QuoteCollector collector = manyQuotes(100, 2L);
        long cap = 20L;
        Comparator<Quote> buy = Comparator.<Quote>comparingLong(Quote::askPrice)
                .thenComparing((a, b) -> Long.compare(Math.min(b.quantity(), cap), Math.min(a.quantity(), cap)));
        Comparator<Quote> sell = Comparator.<Quote>comparingLong(q -> -q.bidPrice())
                .thenComparing((a, b) -> Long.compare(Math.min(b.quantity(), cap), Math.min(a.quantity(), cap)));
        assertThat(ranked(new BestPriceAndSizeStrategy(), collector, 0, cap)).isEqualTo(reference(collector, buy));
        assertThat(ranked(new BestPriceAndSizeStrategy(), collector, 1, cap)).isEqualTo(reference(collector, sell));
    }

    @Test
    @DisplayName("weighted orders as before ties in list order")
    void weightedOrdersAsBeforeTiesInListOrder() {
        QuoteCollector collector = manyQuotes(100, 3L);
        List<Quote> quotes = collector.collectTradeableQuotes();
        long minP = quotes.stream().mapToLong(Quote::askPrice).min().orElseThrow();
        long rangeP = quotes.stream().mapToLong(Quote::askPrice).max().orElseThrow() - minP;
        long minQ = quotes.stream().mapToLong(Quote::quantity).min().orElseThrow();
        long rangeQ = quotes.stream().mapToLong(Quote::quantity).max().orElseThrow() - minQ;
        ToDoubleFunction<Quote> score = q -> 0.7 * (1.0 - (double) (q.askPrice() - minP) / rangeP)
                + 0.3 * (double) (q.quantity() - minQ) / rangeQ;
        Comparator<Quote> byScore = (a, b) -> Double.compare(score.applyAsDouble(b), score.applyAsDouble(a));

        assertThat(ranked(new WeightedStrategy(0.7, 0.3), collector, 0, Long.MAX_VALUE))
                .isEqualTo(reference(collector, byScore));
    }

    @Test
    @DisplayName("equal quotes keep the collectors order under every strategy")
    void equalQuotesKeepTheCollectorsOrderUnderEveryStrategy() {
        QuoteCollector collector = prepareCollector(10);
        for (int i = 1; i <= 5; i++) {
            collector.addOrReplace(i, 100L * i, 10_000L, 10_100L, 50L, 1, 0L, true);
        }
        for (final QuoteSelectionStrategy strategy : List.of(new BestPriceStrategy(), new BestPriceAndSizeStrategy(),
                new WeightedStrategy(0.5, 0.5))) {
            assertThat(ranked(strategy, collector, 0, Long.MAX_VALUE)).containsExactly(100L, 200L, 300L, 400L, 500L);
            assertThat(ranked(strategy, collector, 1, Long.MAX_VALUE)).containsExactly(100L, 200L, 300L, 400L, 500L);
        }
    }
}
