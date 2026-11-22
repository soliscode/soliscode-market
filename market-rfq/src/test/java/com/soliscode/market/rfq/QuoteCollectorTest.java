/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Quote;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertNotNull;

@Tag("unit")
class QuoteCollectorTest {

    private static final int MAX_DEALERS = 8;
    private QuoteCollector collector;

    @BeforeEach
    void setUp() {
        collector = new QuoteCollector(MAX_DEALERS);
    }

    // --- AC-RFQ-06: Quote acceptance ---

    @Test
    @DisplayName("should add new quote from dealer")
    void shouldAddNewQuoteFromDealer() {
        boolean accepted = collector.addOrReplace(1, 100L, 10000L, 10100L, 50L, 1, 0L, true);
        assertThat(accepted).isTrue();
        assertThat(collector.tradeableQuoteCount()).isEqualTo(1);
        QuoteEntry entry = Objects.requireNonNull(collector.getByQuoteId(100L));
        assertThat(entry).isNotNull();
        assertThat(entry.dealerSessionId()).isEqualTo(1);
        assertThat(entry.bidPrice()).isEqualTo(10000L);
        assertThat(entry.askPrice()).isEqualTo(10100L);
        assertThat(entry.quantity()).isEqualTo(50L);
    }

    // --- AC-RFQ-25: Indicative tracking ---

    @Test
    @DisplayName("should track indicative quote separately from tradeable count")
    void shouldTrackIndicativeQuoteSeparatelyFromTradeableCount() {
        collector.addOrReplace(1, 100L, 10000L, 10100L, 50L, 0, 0L, true); // indicative
        assertThat(collector.tradeableQuoteCount()).isEqualTo(0);
        QuoteEntry entry = Objects.requireNonNull(collector.getByQuoteId(100L));
        assertThat(entry).isNotNull();
        assertThat(entry.isActive()).isTrue();
        assertThat(entry.isTradeable()).isFalse();
    }

    // --- AC-RFQ-15: Quote replace ---

    @Test
    @DisplayName("should replace quote when update allowed")
    void shouldReplaceQuoteWhenUpdateAllowed() {
        collector.addOrReplace(1, 100L, 10000L, 10100L, 50L, 1, 0L, true);
        boolean replaced = collector.addOrReplace(1, 200L, 11000L, 11100L, 60L, 1, 0L, true);
        assertThat(replaced).isTrue();
        QuoteEntry entry = Objects.requireNonNull(collector.getByQuoteId(200L));
        assertThat(entry).isNotNull();
        assertThat(entry.bidPrice()).isEqualTo(11000L);
        assertThat(collector.tradeableQuoteCount()).isEqualTo(1);
    }

    // --- AC-RFQ-16: Duplicate rejection ---

    @Test
    @DisplayName("should reject duplicate when update not allowed")
    void shouldRejectDuplicateWhenUpdateNotAllowed() {
        collector.addOrReplace(1, 100L, 10000L, 10100L, 50L, 1, 0L, false);
        boolean accepted = collector.addOrReplace(1, 200L, 11000L, 11100L, 60L, 1, 0L, false);
        assertThat(accepted).isFalse();
        assertThat(collector.lastRejectReason()).contains("Duplicate");
    }

    // --- AC-RFQ-19: Passed dealer rejection ---

    @Test
    @DisplayName("should reject quote from passed dealer")
    void shouldRejectQuoteFromPassedDealer() {
        collector.addOrReplace(1, 100L, 10000L, 10100L, 50L, 1, 0L, true);
        collector.passByDealer(1);
        boolean accepted = collector.addOrReplace(1, 200L, 11000L, 11100L, 60L, 1, 0L, true);
        assertThat(accepted).isFalse();
        assertThat(collector.lastRejectReason()).contains("passed");
    }

    // --- AC-RFQ-18: Pass tracking ---

    @Test
    @DisplayName("should mark dealer as passed")
    void shouldMarkDealerAsPassed() {
        collector.addOrReplace(1, 100L, 10000L, 10100L, 50L, 1, 0L, true);
        assertThat(collector.tradeableQuoteCount()).isEqualTo(1);
        collector.passByDealer(1);
        assertThat(collector.tradeableQuoteCount()).isEqualTo(0);
        QuoteEntry entry = Objects.requireNonNull(collector.getByQuoteId(100L));
        assertNotNull(entry);
        assertThat(entry.isActive()).isFalse();
    }

    // --- AC-RFQ-17: Quote withdrawal ---

    @Test
    @DisplayName("should withdraw dealer quote")
    void shouldWithdrawDealerQuote() {
        collector.addOrReplace(1, 100L, 10000L, 10100L, 50L, 1, 0L, true);
        collector.withdrawByDealer(1);
        assertThat(collector.tradeableQuoteCount()).isEqualTo(0);
        QuoteEntry entry = Objects.requireNonNull(collector.getByQuoteId(100L));
        assertNotNull(entry);
        assertThat(entry.isActive()).isFalse();
    }

    // --- AC-RFQ-28/29: Per-quote expiry ---

    @Test
    @DisplayName("should expire individual quote by quote id")
    void shouldExpireIndividualQuoteByQuoteId() {
        collector.addOrReplace(1, 100L, 10000L, 10100L, 50L, 1, 0L, true);
        collector.expireQuote(100L);
        assertThat(collector.tradeableQuoteCount()).isEqualTo(0);
        QuoteEntry entry = Objects.requireNonNull(collector.getByQuoteId(100L));
        assertNotNull(entry);
        assertThat(entry.isActive()).isFalse();
    }

    @Test
    @DisplayName("should return quote by quote id")
    void shouldReturnQuoteByQuoteId() {
        collector.addOrReplace(1, 100L, 10000L, 10100L, 50L, 1, 0L, true);
        QuoteEntry entry = Objects.requireNonNull(collector.getByQuoteId(100L));
        assertThat(entry).isNotNull();
        assertThat(entry.quoteId()).isEqualTo(100L);
    }

    @Test
    @DisplayName("should return null for unknown quote id")
    void shouldReturnNullForUnknownQuoteId() {
        assertThat(collector.getByQuoteId(999L)).isNull();
    }

    @Test
    @DisplayName("should track countered state")
    void shouldTrackCounteredState() {
        assertThat(collector.wasCountered(1)).isFalse();
        collector.markCountered(1);
        assertThat(collector.wasCountered(1)).isTrue();
    }

    @Test
    @DisplayName("should iterate only active dealers")
    void shouldIterateOnlyActiveDealers() {
        collector.addOrReplace(1, 100L, 10000L, 10100L, 50L, 1, 0L, true);
        collector.addOrReplace(2, 200L, 10000L, 10100L, 50L, 1, 0L, true);
        collector.addOrReplace(3, 300L, 10000L, 10100L, 50L, 1, 0L, true);
        collector.withdrawByDealer(2);

        List<Integer> activeDealers = new ArrayList<>();
        collector.forEachActiveDealer(activeDealers::add);
        assertThat(activeDealers).containsExactlyInAnyOrder(1, 3);
    }

    @Test
    @DisplayName("should not exceed max dealer capacity")
    void shouldNotExceedMaxDealerCapacity() {
        for (int i = 0; i < MAX_DEALERS; i++) {
            assertThat(collector.addOrReplace(i + 1, i + 100L, 10000L, 10100L, 50L, 1, 0L, true)).isTrue();
        }
        boolean accepted = collector.addOrReplace(MAX_DEALERS + 1, 999L, 10000L, 10100L, 50L, 1, 0L, true);
        assertThat(accepted).isFalse();
        assertThat(collector.lastRejectReason()).contains("capacity");
    }

    @Test
    @DisplayName("should reset all state")
    void shouldResetAllState() {
        collector.addOrReplace(1, 100L, 10000L, 10100L, 50L, 1, 0L, true);
        collector.addOrReplace(2, 200L, 10000L, 10100L, 50L, 0, 0L, true);
        collector.markCountered(1);
        collector.reset();
        assertThat(collector.tradeableQuoteCount()).isEqualTo(0);
        assertThat(collector.getByQuoteId(100L)).isNull();
        assertThat(collector.wasCountered(1)).isFalse();
    }

    @Test
    @DisplayName("should allow resubmit after quote expiry")
    void shouldAllowResubmitAfterQuoteExpiry() {
        collector.addOrReplace(1, 100L, 10000L, 10100L, 50L, 1, 0L, true);
        collector.expireQuote(100L);
        // After expiry, the dealer can submit a new quote
        boolean accepted = collector.addOrReplace(1, 200L, 11000L, 11100L, 60L, 1, 0L, true);
        // Note: The current implementation may or may not allow re-submission after expiry.
        // This tests the design intent.
        assertThat(accepted).isTrue();
    }

    @Test
    @DisplayName("should not update tradeable count for indicative to indicative update")
    void shouldNotUpdateTradeableCountForIndicativeToIndicativeUpdate() {
        collector.addOrReplace(1, 100L, 10000L, 10100L, 50L, 0, 0L, true);
        assertThat(collector.tradeableQuoteCount()).isEqualTo(0);
        collector.addOrReplace(1, 200L, 11000L, 11100L, 60L, 0, 0L, true);
        assertThat(collector.tradeableQuoteCount()).isEqualTo(0);
    }

    @Test
    @DisplayName("should update tradeable count on indicative to tradeable upgrade")
    void shouldUpdateTradeableCountOnIndicativeToTradeableUpgrade() {
        collector.addOrReplace(1, 100L, 10000L, 10100L, 50L, 0, 0L, true);
        assertThat(collector.tradeableQuoteCount()).isEqualTo(0);
        collector.addOrReplace(1, 200L, 11000L, 11100L, 60L, 1, 0L, true);
        assertThat(collector.tradeableQuoteCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("should collect tradeable quotes")
    void shouldCollectTradeableQuotes() {
        collector.addOrReplace(1, 100L, 10000L, 10100L, 50L, 1, 0L, true);
        collector.addOrReplace(2, 200L, 10000L, 10100L, 50L, 0, 0L, true); // indicative
        collector.addOrReplace(3, 300L, 10000L, 10100L, 50L, 1, 0L, true);
        List<Quote> tradeable = collector.collectTradeableQuotes();
        assertThat(tradeable).hasSize(2);
    }

    @Test
    @DisplayName("should collect all active quotes")
    void shouldCollectAllActiveQuotes() {
        collector.addOrReplace(1, 100L, 10000L, 10100L, 50L, 1, 0L, true);
        collector.addOrReplace(2, 200L, 10000L, 10100L, 50L, 0, 0L, true);
        collector.addOrReplace(3, 300L, 10000L, 10100L, 50L, 1, 0L, true);
        collector.withdrawByDealer(3);
        List<Quote> active = collector.collectAllActiveQuotes();
        assertThat(active).hasSize(2);
    }
}
