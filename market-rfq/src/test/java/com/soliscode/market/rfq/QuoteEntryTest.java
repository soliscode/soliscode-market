package com.soliscode.market.rfq;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class QuoteEntryTest {

    @Test
    void should_storeAllFields_whenSet() {
        QuoteEntry entry = new QuoteEntry();
        entry.set(5, 100L, 10000L, 10100L, 50L, 1, 999L);
        assertThat(entry.dealerSessionId()).isEqualTo(5);
        assertThat(entry.quoteId()).isEqualTo(100L);
        assertThat(entry.bidPrice()).isEqualTo(10000L);
        assertThat(entry.askPrice()).isEqualTo(10100L);
        assertThat(entry.quantity()).isEqualTo(50L);
        assertThat(entry.quoteType()).isEqualTo(1);
        assertThat(entry.validUntilEpochMs()).isEqualTo(999L);
    }

    @Test
    void should_beActiveTradeable_whenQuoteTypeIsOne() {
        QuoteEntry entry = new QuoteEntry();
        entry.set(1, 100L, 10000L, 10100L, 50L, 1, 0L);
        assertThat(entry.isActive()).isTrue();
        assertThat(entry.isTradeable()).isTrue();
    }

    @Test
    void should_beActiveIndicative_whenQuoteTypeIsZero() {
        QuoteEntry entry = new QuoteEntry();
        entry.set(1, 100L, 10000L, 10100L, 50L, 0, 0L);
        assertThat(entry.isActive()).isTrue();
        assertThat(entry.isTradeable()).isFalse();
    }

    @Test
    void should_markPassed() {
        QuoteEntry entry = new QuoteEntry();
        entry.set(1, 100L, 10000L, 10100L, 50L, 1, 0L);
        entry.markPassed();
        assertThat(entry.isActive()).isFalse();
        assertThat(entry.isTradeable()).isFalse();
    }

    @Test
    void should_markWithdrawn() {
        QuoteEntry entry = new QuoteEntry();
        entry.set(1, 100L, 10000L, 10100L, 50L, 1, 0L);
        entry.markWithdrawn();
        assertThat(entry.isActive()).isFalse();
    }

    @Test
    void should_markExpired() {
        QuoteEntry entry = new QuoteEntry();
        entry.set(1, 100L, 10000L, 10100L, 50L, 1, 0L);
        entry.markExpired();
        assertThat(entry.isActive()).isFalse();
    }

    @Test
    void should_returnMaxValue_whenValidUntilTimeIsZero() {
        QuoteEntry entry = new QuoteEntry();
        entry.set(1, 100L, 10000L, 10100L, 50L, 1, 0L);
        assertThat(entry.validUntilEpochMs()).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    void should_resetAllFields() {
        QuoteEntry entry = new QuoteEntry();
        entry.set(5, 100L, 10000L, 10100L, 50L, 1, 999L);
        entry.reset();
        assertThat(entry.dealerSessionId()).isEqualTo(0);
        assertThat(entry.quoteId()).isEqualTo(0L);
        assertThat(entry.bidPrice()).isEqualTo(0L);
        assertThat(entry.askPrice()).isEqualTo(0L);
        assertThat(entry.quantity()).isEqualTo(0L);
        assertThat(entry.quoteType()).isEqualTo(0);
    }

    @Test
    void should_updateQuote_preservingDealerSessionId() {
        QuoteEntry entry = new QuoteEntry();
        entry.set(5, 100L, 10000L, 10100L, 50L, 1, 0L);
        entry.update(200L, 11000L, 11100L, 60L, 1, 0L);
        assertThat(entry.dealerSessionId()).isEqualTo(5);
        assertThat(entry.quoteId()).isEqualTo(200L);
        assertThat(entry.bidPrice()).isEqualTo(11000L);
    }
}
