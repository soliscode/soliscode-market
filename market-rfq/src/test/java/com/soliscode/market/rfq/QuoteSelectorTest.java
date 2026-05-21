package com.soliscode.market.rfq;

import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Quote;
import com.soliscode.market.rfq.strategy.BestPriceStrategy;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class QuoteSelectorTest {

    private QuoteCollector prepareCollector(final int maxDealers) {
        return new QuoteCollector(maxDealers);
    }

    // --- AC-RFQ-25: Tradeable first, indicative appended ---

    @Test
    void should_rankTradeableQuotes_byStrategy() {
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
    void should_returnEmpty_whenNoTradeableQuotes() {
        QuoteSelector selector = new QuoteSelector(new BestPriceStrategy());
        QuoteCollector collector = prepareCollector(10);
        collector.addOrReplace(1, 100L, 10000L, 10100L, 50L, 0, 0L, true); // indicative only

        List<Quote> ranked = selector.selectAndRank(collector, 0);
        assertThat(ranked).isEmpty();
    }

    @Test
    void should_handleSingleQuote() {
        QuoteSelector selector = new QuoteSelector(new BestPriceStrategy());
        QuoteCollector collector = prepareCollector(10);
        collector.addOrReplace(1, 100L, 10000L, 10100L, 50L, 1, 0L, true);

        List<Quote> ranked = selector.selectAndRank(collector, 0);
        assertThat(ranked).hasSize(1);
    }

    @Test
    void should_rankSellRfq_byDescendingBid() {
        QuoteSelector selector = new QuoteSelector(new BestPriceStrategy());
        QuoteCollector collector = prepareCollector(10);
        collector.addOrReplace(1, 100L, 10000L, 10100L, 50L, 1, 0L, true); // bid=10000
        collector.addOrReplace(2, 200L, 10200L, 10300L, 50L, 1, 0L, true); // bid=10200

        List<Quote> ranked = selector.selectAndRank(collector, 1); // SELL
        assertThat(ranked.get(0).bidPrice()).isEqualTo(10200L); // highest bid first
    }

    @Test
    void should_excludeWithdrawnQuotes_fromRanking() {
        QuoteSelector selector = new QuoteSelector(new BestPriceStrategy());
        QuoteCollector collector = prepareCollector(10);
        collector.addOrReplace(1, 100L, 10000L, 10100L, 50L, 1, 0L, true);
        collector.addOrReplace(2, 200L, 10000L, 10050L, 50L, 1, 0L, true);
        collector.withdrawByDealer(2);

        List<Quote> ranked = selector.selectAndRank(collector, 0);
        assertThat(ranked).hasSize(1);
        assertThat(ranked.get(0).quoteId()).isEqualTo(100L);
    }
}
