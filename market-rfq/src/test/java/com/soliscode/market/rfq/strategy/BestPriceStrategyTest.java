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
class BestPriceStrategyTest {

    private final BestPriceStrategy strategy = new BestPriceStrategy();

    private QuoteEntry makeQuote(final int dealerSessionId, final long quoteId, final long bidPx, final long askPx,
                                 final long qty) {
        QuoteEntry entry = new QuoteEntry();
        entry.set(dealerSessionId, quoteId, bidPx, askPx, qty, 1, 0L);
        return entry;
    }

    // --- AC-RFQ-30: BUY ranking by ascending ask ---

    @Test
    @DisplayName("should rank buy rfq by ascending ask price")
    void shouldRankBuyRfqByAscendingAskPrice() {
        List<Quote> quotes = new ArrayList<>(List.of(
                makeQuote(1, 100L, 10000L, 10300L, 50L),
                makeQuote(2, 200L, 10000L, 10100L, 50L),
                makeQuote(3, 300L, 10000L, 10200L, 50L)));
        List<Quote> ranked = strategy.rank(quotes, Side.BUY);
        assertThat(ranked.get(0).askPrice()).isEqualTo(10100L);
        assertThat(ranked.get(1).askPrice()).isEqualTo(10200L);
        assertThat(ranked.get(2).askPrice()).isEqualTo(10300L);
    }

    @Test
    @DisplayName("should rank sell rfq by descending bid price")
    void shouldRankSellRfqByDescendingBidPrice() {
        List<Quote> quotes = new ArrayList<>(List.of(
                makeQuote(1, 100L, 10100L, 10200L, 50L),
                makeQuote(2, 200L, 10300L, 10400L, 50L),
                makeQuote(3, 300L, 10200L, 10300L, 50L)));
        List<Quote> ranked = strategy.rank(quotes, Side.SELL);
        assertThat(ranked.get(0).bidPrice()).isEqualTo(10300L);
        assertThat(ranked.get(1).bidPrice()).isEqualTo(10200L);
        assertThat(ranked.get(2).bidPrice()).isEqualTo(10100L);
    }

    @Test
    @DisplayName("should break tie by submission order for buy")
    void shouldBreakTieBySubmissionOrderForBuy() {
        List<Quote> quotes = new ArrayList<>(List.of(
                makeQuote(1, 100L, 10000L, 10100L, 50L),
                makeQuote(2, 200L, 10000L, 10100L, 50L)));
        List<Quote> ranked = strategy.rank(quotes, Side.BUY);
        // Equal prices: original order preserved (stable sort)
        assertThat(ranked.get(0).quoteId()).isEqualTo(100L);
        assertThat(ranked.get(1).quoteId()).isEqualTo(200L);
    }

    @Test
    @DisplayName("should break tie by submission order for sell")
    void shouldBreakTieBySubmissionOrderForSell() {
        List<Quote> quotes = new ArrayList<>(List.of(
                makeQuote(1, 100L, 10100L, 10200L, 50L),
                makeQuote(2, 200L, 10100L, 10200L, 50L)));
        List<Quote> ranked = strategy.rank(quotes, Side.SELL);
        assertThat(ranked.get(0).quoteId()).isEqualTo(100L);
    }

    @Test
    @DisplayName("should handle single quote list")
    void shouldHandleSingleQuoteList() {
        List<Quote> quotes = new ArrayList<>(List.of(
                makeQuote(1, 100L, 10000L, 10100L, 50L)));
        List<Quote> ranked = strategy.rank(quotes, Side.BUY);
        assertThat(ranked).hasSize(1);
    }

    @Test
    @DisplayName("should handle empty list")
    void shouldHandleEmptyList() {
        List<Quote> quotes = new ArrayList<>();
        List<Quote> ranked = strategy.rank(quotes, Side.BUY);
        assertThat(ranked).isEmpty();
    }
}
