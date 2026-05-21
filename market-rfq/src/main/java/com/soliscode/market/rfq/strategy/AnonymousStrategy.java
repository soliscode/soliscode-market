package com.soliscode.market.rfq.strategy;

import com.soliscode.market.api.AnonymizationStrategy;
import com.soliscode.market.api.RfqStage;

/// Always returns an opaque identifier. Real identity is never revealed.
/// Uses the lower 16 bits of quoteId as the opaque identifier.
///
/// Thread safety: stateless. Safe for any access pattern.
public class AnonymousStrategy implements AnonymizationStrategy {

    /// Creates an anonymous strategy instance.
    public AnonymousStrategy() {}

    @Override
    public int anonymize(final int dealerSessionId, final long quoteId) {
        return (int) (quoteId & 0xFFFF); // opaque identifier
    }

    @Override
    public boolean shouldDisclose(final RfqStage stage) {
        return false; // never disclose
    }
}
