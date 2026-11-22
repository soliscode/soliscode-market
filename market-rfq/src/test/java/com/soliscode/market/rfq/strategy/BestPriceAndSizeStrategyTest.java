/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq.strategy;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Quote;
import com.soliscode.market.api.Side;
import com.soliscode.market.rfq.QuoteEntry;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class BestPriceAndSizeStrategyTest {

    private final BestPriceAndSizeStrategy strategy = new BestPriceAndSizeStrategy();

    private QuoteEntry makeQuote(final int dealerSid, final long quoteId, final long bidPx, final long askPx,
                                 final long qty) {
        QuoteEntry entry = new QuoteEntry();
        entry.set(dealerSid, quoteId, bidPx, askPx, qty, 1, 0L);
        return entry;
    }

    @Test
    @DisplayName("should rank buy rfq price first then size")
    void shouldRankBuyRfqPriceFirstThenSize() {
        List<Quote> quotes = new ArrayList<>(List.of(
                makeQuote(1, 100L, 10000L, 10100L, 100L),
                makeQuote(2, 200L, 10000L, 10100L, 200L))); // same ask, larger qty
        List<Quote> ranked = strategy.rank(quotes, Side.BUY);
        assertThat(ranked.get(0).quantity()).isEqualTo(200L); // larger qty wins
    }

    @Test
    @DisplayName("should prefer better price over larger size")
    void shouldPreferBetterPriceOverLargerSize() {
        List<Quote> quotes = new ArrayList<>(List.of(
                makeQuote(1, 100L, 10000L, 10050L, 50L),   // lower ask, smaller qty
                makeQuote(2, 200L, 10000L, 10100L, 200L))); // higher ask, larger qty
        List<Quote> ranked = strategy.rank(quotes, Side.BUY);
        assertThat(ranked.get(0).askPrice()).isEqualTo(10050L); // better price wins
    }

    @Test
    @DisplayName("should rank sell rfq by bid descending then size")
    void shouldRankSellRfqByBidDescendingThenSize() {
        List<Quote> quotes = new ArrayList<>(List.of(
                makeQuote(1, 100L, 10100L, 10200L, 100L),
                makeQuote(2, 200L, 10100L, 10200L, 200L))); // same bid, larger qty
        List<Quote> ranked = strategy.rank(quotes, Side.SELL);
        assertThat(ranked.get(0).quantity()).isEqualTo(200L);
    }

    @Test
    @DisplayName("should rank sell rfq price over size")
    void shouldRankSellRfqPriceOverSize() {
        List<Quote> quotes = new ArrayList<>(List.of(
                makeQuote(1, 100L, 10050L, 10200L, 200L),  // lower bid, larger qty
                makeQuote(2, 200L, 10100L, 10200L, 50L))); // higher bid, smaller qty
        List<Quote> ranked = strategy.rank(quotes, Side.SELL);
        assertThat(ranked.get(0).bidPrice()).isEqualTo(10100L); // higher bid wins
    }

    @Test
    @DisplayName("T-0358: size ranks on the side ranked, the offer's for a buy and the bid's for a sell")
    void sizeRanksOnTheSideRanked() {
        QuoteEntry deepBid = makeQuote(1, 100L, 10000L, 10100L, 10L);
        deepBid.sizes(10L, 5L, 10L, 5L);
        QuoteEntry even = makeQuote(2, 200L, 10000L, 10100L, 8L);
        even.sizes(8L, 8L, 8L, 8L);

        assertThat(strategy.rank(new ArrayList<>(List.of(deepBid, even)), Side.BUY).get(0).quoteId())
                .as("lifting the offer: 8 beats 5").isEqualTo(200L);
        assertThat(strategy.rank(new ArrayList<>(List.of(even, deepBid)), Side.SELL).get(0).quoteId())
                .as("hitting the bid: 10 beats 8").isEqualTo(100L);
    }
}
