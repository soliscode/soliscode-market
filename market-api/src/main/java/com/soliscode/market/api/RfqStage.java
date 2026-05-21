package com.soliscode.market.api;

/// RFQ lifecycle stage used by AnonymizationStrategy to determine disclosure timing.
public enum RfqStage {
    /// Quotes are being presented to the requester.
    QUOTE_PRESENTATION,
    /// A trade is being executed from an accepted quote.
    TRADE_EXECUTION
}
