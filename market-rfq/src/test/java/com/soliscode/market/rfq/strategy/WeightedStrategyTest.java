package com.soliscode.market.rfq.strategy;

import java.util.ArrayList;
import java.util.List;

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
    void should_rankByWeightedScore_forBuyRfq_priceOnly() {
        WeightedStrategy strategy = new WeightedStrategy(1.0, 0.0);
        List<Quote> quotes = new ArrayList<>(List.of(
                makeQuote(1, 100L, 10000L, 10200L, 50L),
                makeQuote(2, 200L, 10000L, 10100L, 50L)));
        List<Quote> ranked = strategy.rank(quotes, Side.BUY);
        assertThat(ranked.get(0).askPrice()).isEqualTo(10100L); // lower ask wins for BUY
    }

    @Test
    void should_rankByWeightedScore_withMixedWeights() {
        WeightedStrategy strategy = new WeightedStrategy(0.5, 0.5);
        List<Quote> quotes = new ArrayList<>(List.of(
                makeQuote(1, 100L, 10000L, 10200L, 100L),
                makeQuote(2, 200L, 10000L, 10100L, 50L)));
        List<Quote> ranked = strategy.rank(quotes, Side.BUY);
        // Lower ask but smaller qty vs higher ask but larger qty - mixed weights
        assertThat(ranked).hasSize(2);
    }

    @Test
    void should_notDivideByZero_whenAllPricesEqual() {
        WeightedStrategy strategy = new WeightedStrategy(1.0, 0.0);
        List<Quote> quotes = new ArrayList<>(List.of(
                makeQuote(1, 100L, 10000L, 10100L, 50L),
                makeQuote(2, 200L, 10000L, 10100L, 100L)));
        // Should not throw
        List<Quote> ranked = strategy.rank(quotes, Side.BUY);
        assertThat(ranked).hasSize(2);
    }

    @Test
    void should_handleSingleQuote() {
        WeightedStrategy strategy = new WeightedStrategy(0.5, 0.5);
        List<Quote> quotes = new ArrayList<>(List.of(
                makeQuote(1, 100L, 10000L, 10100L, 50L)));
        List<Quote> ranked = strategy.rank(quotes, Side.BUY);
        assertThat(ranked).hasSize(1);
    }

    @Test
    void should_weightSize_correctly() {
        WeightedStrategy strategy = new WeightedStrategy(0.0, 1.0);
        List<Quote> quotes = new ArrayList<>(List.of(
                makeQuote(1, 100L, 10000L, 10100L, 50L),
                makeQuote(2, 200L, 10000L, 10100L, 200L)));
        List<Quote> ranked = strategy.rank(quotes, Side.BUY);
        assertThat(ranked.get(0).quantity()).isEqualTo(200L); // larger qty wins
    }

    @Test
    void should_handleEmptyList() {
        WeightedStrategy strategy = new WeightedStrategy(0.5, 0.5);
        List<Quote> quotes = new ArrayList<>();
        List<Quote> ranked = strategy.rank(quotes, Side.BUY);
        assertThat(ranked).isEmpty();
    }
}
