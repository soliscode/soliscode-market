package com.soliscode.market.rfq;

import org.agrona.collections.Long2LongHashMap;

import com.soliscode.market.api.AnonymizationStrategy;
import com.soliscode.market.api.RfqStage;

/// Wraps the active `AnonymizationStrategy` and maintains the
/// quoteId-to-dealer mapping needed for post-trade disclosure.
///
/// Uses Agrona `Long2LongHashMap` for allocation-free lookup (no boxed Long keys).
/// Dealer session IDs (int) are stored as long values.
///
/// Thread safety: NOT thread-safe. Called exclusively from the RFQ consumer thread.
public class AnonymizationFilter {

    private static final long MISSING_VALUE = -1L;

    private final AnonymizationStrategy strategy;
    private final Long2LongHashMap quoteToDealer;

    /// Creates a filter backed by the given strategy.
    ///
    /// @param strategyArg the anonymization strategy to apply
    public AnonymizationFilter(final AnonymizationStrategy strategyArg) {
        this.strategy = strategyArg;
        this.quoteToDealer = new Long2LongHashMap(MISSING_VALUE);
    }

    /// Registers a quote's dealer mapping for potential post-trade reveal.
    ///
    /// @param quoteId the quote identifier
    /// @param dealerSessionId the dealer's session identifier
    public void register(final long quoteId, final int dealerSessionId) {
        quoteToDealer.put(quoteId, dealerSessionId);
    }

    /// Returns the identifier to present to the requester.
    ///
    /// @param dealerSessionId the real dealer session identifier
    /// @param quoteId the quote identifier
    /// @return the anonymized or real identifier per strategy
    public int anonymize(final int dealerSessionId, final long quoteId) {
        return strategy.anonymize(dealerSessionId, quoteId);
    }

    /// Returns the real dealer session ID if disclosure is allowed at this stage,
    /// otherwise returns the anonymized identifier.
    ///
    /// @param quoteId the quote identifier
    /// @param dealerSessionId the real dealer session identifier
    /// @param stage the current RFQ stage
    /// @return the real or anonymized identifier depending on stage
    public int revealIfAllowed(final long quoteId, final int dealerSessionId, final RfqStage stage) {
        if (strategy.shouldDisclose(stage)) {
            return dealerSessionId;
        }
        return strategy.anonymize(dealerSessionId, quoteId);
    }

    /// Removes the mappings for all quotes in the given collector on terminal state.
    /// Full map clear -- called when the owning `RfqProcessor` is reset.
    ///
    /// @param collector the quote collector whose mappings should be removed
    public void removeAll(final QuoteCollector collector) {
        quoteToDealer.clear();
    }
}
