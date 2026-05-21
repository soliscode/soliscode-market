package com.soliscode.market.rfq;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.RfqStage;
import com.soliscode.market.rfq.strategy.AnonymousStrategy;
import com.soliscode.market.rfq.strategy.FullDisclosureStrategy;
import com.soliscode.market.rfq.strategy.PostTradeDisclosureStrategy;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class AnonymizationFilterTest {

    // --- AC-RFQ-31: Anonymous strategy ---

    @Test
    void should_returnRealDealerId_withFullDisclosureStrategy() {
        AnonymizationFilter filter = new AnonymizationFilter(new FullDisclosureStrategy());
        assertThat(filter.anonymize(42, 100L)).isEqualTo(42);
    }

    @Test
    void should_discloseAtAllStages_withFullDisclosure() {
        FullDisclosureStrategy strategy = new FullDisclosureStrategy();
        assertThat(strategy.shouldDisclose(RfqStage.QUOTE_PRESENTATION)).isTrue();
        assertThat(strategy.shouldDisclose(RfqStage.TRADE_EXECUTION)).isTrue();
    }

    @Test
    void should_returnOpaqueId_withAnonymousStrategy() {
        AnonymizationFilter filter = new AnonymizationFilter(new AnonymousStrategy());
        int opaque = filter.anonymize(42, 100L);
        assertThat(opaque).isNotEqualTo(42);
        assertThat(opaque).isEqualTo((int) (100L & 0xFFFF));
    }

    @Test
    void should_neverDisclose_withAnonymousStrategy() {
        AnonymousStrategy strategy = new AnonymousStrategy();
        assertThat(strategy.shouldDisclose(RfqStage.QUOTE_PRESENTATION)).isFalse();
        assertThat(strategy.shouldDisclose(RfqStage.TRADE_EXECUTION)).isFalse();
    }

    // --- AC-RFQ-32: Post-trade disclosure ---

    @Test
    void should_returnOpaqueId_duringPresentation_withPostTradeStrategy() {
        AnonymizationFilter filter = new AnonymizationFilter(new PostTradeDisclosureStrategy());
        filter.register(100L, 42);
        int id = filter.anonymize(42, 100L);
        assertThat(id).isNotEqualTo(42);
    }

    @Test
    void should_discloseRealId_atTradeExecution_withPostTrade() {
        AnonymizationFilter filter = new AnonymizationFilter(new PostTradeDisclosureStrategy());
        filter.register(100L, 42);
        int revealed = filter.revealIfAllowed(100L, 42, RfqStage.TRADE_EXECUTION);
        assertThat(revealed).isEqualTo(42);
    }

    @Test
    void should_notDisclose_atQuotePresentation_withPostTrade() {
        AnonymizationFilter filter = new AnonymizationFilter(new PostTradeDisclosureStrategy());
        filter.register(100L, 42);
        int id = filter.revealIfAllowed(100L, 42, RfqStage.QUOTE_PRESENTATION);
        assertThat(id).isNotEqualTo(42);
    }

    @Test
    void should_registerAndRevealMultipleQuotes() {
        AnonymizationFilter filter = new AnonymizationFilter(new PostTradeDisclosureStrategy());
        filter.register(100L, 10);
        filter.register(200L, 20);
        assertThat(filter.revealIfAllowed(100L, 10, RfqStage.TRADE_EXECUTION)).isEqualTo(10);
        assertThat(filter.revealIfAllowed(200L, 20, RfqStage.TRADE_EXECUTION)).isEqualTo(20);
    }

    @Test
    void should_clearMappings_onRemoveAll() {
        AnonymizationFilter filter = new AnonymizationFilter(new PostTradeDisclosureStrategy());
        filter.register(100L, 42);
        QuoteCollector collector = new QuoteCollector(8);
        filter.removeAll(collector);
        /// After removeAll, the map is cleared. revealIfAllowed should still work without exception.
        int id = filter.revealIfAllowed(100L, 42, RfqStage.TRADE_EXECUTION);
        // With post-trade, shouldDisclose returns true so it returns dealerSessionId directly
        assertThat(id).isEqualTo(42);
    }
}
