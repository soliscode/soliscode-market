package com.soliscode.market.rfq.strategy;

import com.soliscode.market.api.AnonymizationStrategy;
import com.soliscode.market.api.RfqStage;

/// Returns opaque identifier during quote presentation.
/// Real identity disclosed only after trade execution.
///
/// Thread safety: stateless. Safe for single-threaded access from the RFQ consumer thread.
public class PostTradeDisclosureStrategy implements AnonymizationStrategy {

    /// Creates a post-trade disclosure strategy instance.
    public PostTradeDisclosureStrategy() {}

    @Override
    public int anonymize(final int dealerSessionId, final long quoteId) {
        return (int) (quoteId & 0xFFFF); // opaque during presentation
    }

    @Override
    public boolean shouldDisclose(final RfqStage stage) {
        return stage == RfqStage.TRADE_EXECUTION;
    }
}
