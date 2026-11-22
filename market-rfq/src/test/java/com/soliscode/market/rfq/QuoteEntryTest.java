/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class QuoteEntryTest {

    @Test
    @DisplayName("should store all fields when set")
    void shouldStoreAllFieldsWhenSet() {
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
    @DisplayName("should be active tradeable when quote type is one")
    void shouldBeActiveTradeableWhenQuoteTypeIsOne() {
        QuoteEntry entry = new QuoteEntry();
        entry.set(1, 100L, 10000L, 10100L, 50L, 1, 0L);
        assertThat(entry.isActive()).isTrue();
        assertThat(entry.isTradeable()).isTrue();
    }

    @Test
    @DisplayName("should be active indicative when quote type is zero")
    void shouldBeActiveIndicativeWhenQuoteTypeIsZero() {
        QuoteEntry entry = new QuoteEntry();
        entry.set(1, 100L, 10000L, 10100L, 50L, 0, 0L);
        assertThat(entry.isActive()).isTrue();
        assertThat(entry.isTradeable()).isFalse();
    }

    @Test
    @DisplayName("should mark passed")
    void shouldMarkPassed() {
        QuoteEntry entry = new QuoteEntry();
        entry.set(1, 100L, 10000L, 10100L, 50L, 1, 0L);
        entry.markPassed();
        assertThat(entry.isActive()).isFalse();
        assertThat(entry.isTradeable()).isFalse();
    }

    @Test
    @DisplayName("should mark withdrawn")
    void shouldMarkWithdrawn() {
        QuoteEntry entry = new QuoteEntry();
        entry.set(1, 100L, 10000L, 10100L, 50L, 1, 0L);
        entry.markWithdrawn();
        assertThat(entry.isActive()).isFalse();
    }

    @Test
    @DisplayName("should mark expired")
    void shouldMarkExpired() {
        QuoteEntry entry = new QuoteEntry();
        entry.set(1, 100L, 10000L, 10100L, 50L, 1, 0L);
        entry.markExpired();
        assertThat(entry.isActive()).isFalse();
    }

    @Test
    @DisplayName("should return max value when valid until time is zero")
    void shouldReturnMaxValueWhenValidUntilTimeIsZero() {
        QuoteEntry entry = new QuoteEntry();
        entry.set(1, 100L, 10000L, 10100L, 50L, 1, 0L);
        assertThat(entry.validUntilEpochMs()).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    @DisplayName("should reset all fields")
    void shouldResetAllFields() {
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
    @DisplayName("should update quote preserving dealer session id")
    void shouldUpdateQuotePreservingDealerSessionId() {
        QuoteEntry entry = new QuoteEntry();
        entry.set(5, 100L, 10000L, 10100L, 50L, 1, 0L);
        entry.update(200L, 11000L, 11100L, 60L, 1, 0L);
        assertThat(entry.dealerSessionId()).isEqualTo(5);
        assertThat(entry.quoteId()).isEqualTo(200L);
        assertThat(entry.bidPrice()).isEqualTo(11000L);
    }
}
