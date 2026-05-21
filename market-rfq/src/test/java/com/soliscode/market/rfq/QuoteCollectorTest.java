package com.soliscode.market.rfq;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import org.junit.jupiter.api.BeforeEach;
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
    void should_addNewQuote_fromDealer() {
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
    void should_trackIndicativeQuote_separatelyFromTradeableCount() {
        collector.addOrReplace(1, 100L, 10000L, 10100L, 50L, 0, 0L, true); // indicative
        assertThat(collector.tradeableQuoteCount()).isEqualTo(0);
        QuoteEntry entry = Objects.requireNonNull(collector.getByQuoteId(100L));
        assertThat(entry).isNotNull();
        assertThat(entry.isActive()).isTrue();
        assertThat(entry.isTradeable()).isFalse();
    }

    // --- AC-RFQ-15: Quote replace ---

    @Test
    void should_replaceQuote_whenUpdateAllowed() {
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
    void should_rejectDuplicate_whenUpdateNotAllowed() {
        collector.addOrReplace(1, 100L, 10000L, 10100L, 50L, 1, 0L, false);
        boolean accepted = collector.addOrReplace(1, 200L, 11000L, 11100L, 60L, 1, 0L, false);
        assertThat(accepted).isFalse();
        assertThat(collector.lastRejectReason()).contains("Duplicate");
    }

    // --- AC-RFQ-19: Passed dealer rejection ---

    @Test
    void should_rejectQuoteFromPassedDealer() {
        collector.addOrReplace(1, 100L, 10000L, 10100L, 50L, 1, 0L, true);
        collector.passByDealer(1);
        boolean accepted = collector.addOrReplace(1, 200L, 11000L, 11100L, 60L, 1, 0L, true);
        assertThat(accepted).isFalse();
        assertThat(collector.lastRejectReason()).contains("passed");
    }

    // --- AC-RFQ-18: Pass tracking ---

    @Test
    void should_markDealerAsPassed() {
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
    void should_withdrawDealerQuote() {
        collector.addOrReplace(1, 100L, 10000L, 10100L, 50L, 1, 0L, true);
        collector.withdrawByDealer(1);
        assertThat(collector.tradeableQuoteCount()).isEqualTo(0);
        QuoteEntry entry = Objects.requireNonNull(collector.getByQuoteId(100L));
        assertNotNull(entry);
        assertThat(entry.isActive()).isFalse();
    }

    // --- AC-RFQ-28/29: Per-quote expiry ---

    @Test
    void should_expireIndividualQuote_byQuoteId() {
        collector.addOrReplace(1, 100L, 10000L, 10100L, 50L, 1, 0L, true);
        collector.expireQuote(100L);
        assertThat(collector.tradeableQuoteCount()).isEqualTo(0);
        QuoteEntry entry = Objects.requireNonNull(collector.getByQuoteId(100L));
        assertNotNull(entry);
        assertThat(entry.isActive()).isFalse();
    }

    @Test
    void should_returnQuoteByQuoteId() {
        collector.addOrReplace(1, 100L, 10000L, 10100L, 50L, 1, 0L, true);
        QuoteEntry entry = Objects.requireNonNull(collector.getByQuoteId(100L));
        assertThat(entry).isNotNull();
        assertThat(entry.quoteId()).isEqualTo(100L);
    }

    @Test
    void should_returnNull_forUnknownQuoteId() {
        assertThat(collector.getByQuoteId(999L)).isNull();
    }

    @Test
    void should_trackCounteredState() {
        assertThat(collector.wasCountered(1)).isFalse();
        collector.markCountered(1);
        assertThat(collector.wasCountered(1)).isTrue();
    }

    @Test
    void should_iterateOnlyActiveDealers() {
        collector.addOrReplace(1, 100L, 10000L, 10100L, 50L, 1, 0L, true);
        collector.addOrReplace(2, 200L, 10000L, 10100L, 50L, 1, 0L, true);
        collector.addOrReplace(3, 300L, 10000L, 10100L, 50L, 1, 0L, true);
        collector.withdrawByDealer(2);

        List<Integer> activeDealers = new ArrayList<>();
        collector.forEachActiveDealer(activeDealers::add);
        assertThat(activeDealers).containsExactlyInAnyOrder(1, 3);
    }

    @Test
    void should_notExceedMaxDealerCapacity() {
        for (int i = 0; i < MAX_DEALERS; i++) {
            assertThat(collector.addOrReplace(i + 1, i + 100L, 10000L, 10100L, 50L, 1, 0L, true)).isTrue();
        }
        boolean accepted = collector.addOrReplace(MAX_DEALERS + 1, 999L, 10000L, 10100L, 50L, 1, 0L, true);
        assertThat(accepted).isFalse();
        assertThat(collector.lastRejectReason()).contains("capacity");
    }

    @Test
    void should_resetAllState() {
        collector.addOrReplace(1, 100L, 10000L, 10100L, 50L, 1, 0L, true);
        collector.addOrReplace(2, 200L, 10000L, 10100L, 50L, 0, 0L, true);
        collector.markCountered(1);
        collector.reset();
        assertThat(collector.tradeableQuoteCount()).isEqualTo(0);
        assertThat(collector.getByQuoteId(100L)).isNull();
        assertThat(collector.wasCountered(1)).isFalse();
    }

    @Test
    void should_allowResubmitAfterQuoteExpiry() {
        collector.addOrReplace(1, 100L, 10000L, 10100L, 50L, 1, 0L, true);
        collector.expireQuote(100L);
        // After expiry, the dealer can submit a new quote
        boolean accepted = collector.addOrReplace(1, 200L, 11000L, 11100L, 60L, 1, 0L, true);
        // Note: The current implementation may or may not allow re-submission after expiry.
        // This tests the design intent.
        assertThat(accepted).isTrue();
    }

    @Test
    void should_notUpdateTradeableCount_forIndicativeToIndicativeUpdate() {
        collector.addOrReplace(1, 100L, 10000L, 10100L, 50L, 0, 0L, true);
        assertThat(collector.tradeableQuoteCount()).isEqualTo(0);
        collector.addOrReplace(1, 200L, 11000L, 11100L, 60L, 0, 0L, true);
        assertThat(collector.tradeableQuoteCount()).isEqualTo(0);
    }

    @Test
    void should_updateTradeableCount_onIndicativeToTradeableUpgrade() {
        collector.addOrReplace(1, 100L, 10000L, 10100L, 50L, 0, 0L, true);
        assertThat(collector.tradeableQuoteCount()).isEqualTo(0);
        collector.addOrReplace(1, 200L, 11000L, 11100L, 60L, 1, 0L, true);
        assertThat(collector.tradeableQuoteCount()).isEqualTo(1);
    }

    @Test
    void should_collectTradeableQuotes() {
        collector.addOrReplace(1, 100L, 10000L, 10100L, 50L, 1, 0L, true);
        collector.addOrReplace(2, 200L, 10000L, 10100L, 50L, 0, 0L, true); // indicative
        collector.addOrReplace(3, 300L, 10000L, 10100L, 50L, 1, 0L, true);
        List<Quote> tradeable = collector.collectTradeableQuotes();
        assertThat(tradeable).hasSize(2);
    }

    @Test
    void should_collectAllActiveQuotes() {
        collector.addOrReplace(1, 100L, 10000L, 10100L, 50L, 1, 0L, true);
        collector.addOrReplace(2, 200L, 10000L, 10100L, 50L, 0, 0L, true);
        collector.addOrReplace(3, 300L, 10000L, 10100L, 50L, 1, 0L, true);
        collector.withdrawByDealer(3);
        List<Quote> active = collector.collectAllActiveQuotes();
        assertThat(active).hasSize(2);
    }
}
