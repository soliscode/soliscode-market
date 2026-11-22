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
class WeightedStrategyTest {

    private QuoteEntry makeQuote(final int dealerSid, final long quoteId, final long bidPx, final long askPx,
                                 final long qty) {
        QuoteEntry entry = new QuoteEntry();
        entry.set(dealerSid, quoteId, bidPx, askPx, qty, 1, 0L);
        return entry;
    }

    @Test
    @DisplayName("should rank by weighted score for buy rfq price only")
    void shouldRankByWeightedScoreForBuyRfqPriceOnly() {
        WeightedStrategy strategy = new WeightedStrategy(1.0, 0.0);
        List<Quote> quotes = new ArrayList<>(List.of(
                makeQuote(1, 100L, 10000L, 10200L, 50L),
                makeQuote(2, 200L, 10000L, 10100L, 50L)));
        List<Quote> ranked = strategy.rank(quotes, Side.BUY);
        assertThat(ranked.get(0).askPrice()).isEqualTo(10100L); // lower ask wins for BUY
    }

    @Test
    @DisplayName("should rank by weighted score with mixed weights")
    void shouldRankByWeightedScoreWithMixedWeights() {
        WeightedStrategy strategy = new WeightedStrategy(0.5, 0.5);
        List<Quote> quotes = new ArrayList<>(List.of(
                makeQuote(1, 100L, 10000L, 10200L, 100L),
                makeQuote(2, 200L, 10000L, 10100L, 50L)));
        List<Quote> ranked = strategy.rank(quotes, Side.BUY);
        // Lower ask but smaller qty vs higher ask but larger qty - mixed weights
        assertThat(ranked).hasSize(2);
    }

    @Test
    @DisplayName("should not divide by zero when all prices equal")
    void shouldNotDivideByZeroWhenAllPricesEqual() {
        WeightedStrategy strategy = new WeightedStrategy(1.0, 0.0);
        List<Quote> quotes = new ArrayList<>(List.of(
                makeQuote(1, 100L, 10000L, 10100L, 50L),
                makeQuote(2, 200L, 10000L, 10100L, 100L)));
        // Should not throw
        List<Quote> ranked = strategy.rank(quotes, Side.BUY);
        assertThat(ranked).hasSize(2);
    }

    @Test
    @DisplayName("should handle single quote")
    void shouldHandleSingleQuote() {
        WeightedStrategy strategy = new WeightedStrategy(0.5, 0.5);
        List<Quote> quotes = new ArrayList<>(List.of(
                makeQuote(1, 100L, 10000L, 10100L, 50L)));
        List<Quote> ranked = strategy.rank(quotes, Side.BUY);
        assertThat(ranked).hasSize(1);
    }

    @Test
    @DisplayName("should weight size correctly")
    void shouldWeightSizeCorrectly() {
        WeightedStrategy strategy = new WeightedStrategy(0.0, 1.0);
        List<Quote> quotes = new ArrayList<>(List.of(
                makeQuote(1, 100L, 10000L, 10100L, 50L),
                makeQuote(2, 200L, 10000L, 10100L, 200L)));
        List<Quote> ranked = strategy.rank(quotes, Side.BUY);
        assertThat(ranked.get(0).quantity()).isEqualTo(200L); // larger qty wins
    }

    @Test
    @DisplayName("should handle empty list")
    void shouldHandleEmptyList() {
        WeightedStrategy strategy = new WeightedStrategy(0.5, 0.5);
        List<Quote> quotes = new ArrayList<>();
        List<Quote> ranked = strategy.rank(quotes, Side.BUY);
        assertThat(ranked).isEmpty();
    }

    @Test
    @DisplayName("T-0358: size scores on the side ranked, the offer's for a buy and the bid's for a sell")
    void sizeScoresOnTheSideRanked() {
        WeightedStrategy sizeOnly = new WeightedStrategy(0.0, 1.0);
        QuoteEntry deepBid = makeQuote(1, 100L, 10000L, 10100L, 10L);
        deepBid.sizes(10L, 5L, 10L, 5L);
        QuoteEntry even = makeQuote(2, 200L, 10000L, 10100L, 8L);
        even.sizes(8L, 8L, 8L, 8L);

        assertThat(sizeOnly.rank(new ArrayList<>(List.of(deepBid, even)), Side.BUY, Long.MAX_VALUE).get(0)
                .quoteId()).as("lifting the offer: 8 beats 5").isEqualTo(200L);
        assertThat(sizeOnly.rank(new ArrayList<>(List.of(even, deepBid)), Side.SELL, Long.MAX_VALUE).get(0)
                .quoteId()).as("hitting the bid: 10 beats 8").isEqualTo(100L);
    }
}
