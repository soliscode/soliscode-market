package com.soliscode.market.rfq.strategy;

import com.soliscode.market.api.AnonymizationStrategy;
import com.soliscode.market.api.RfqStage;

/// Always returns the real dealer session identity.
///
/// Thread safety: stateless. Safe for any access pattern.
public class FullDisclosureStrategy implements AnonymizationStrategy {

    /// Creates a full-disclosure strategy instance.
    public FullDisclosureStrategy() {}

    @Override
    public int anonymize(final int dealerSessionId, final long quoteId) {
        return dealerSessionId;
    }

    @Override
    public boolean shouldDisclose(final RfqStage stage) {
        return true;
    }
}
