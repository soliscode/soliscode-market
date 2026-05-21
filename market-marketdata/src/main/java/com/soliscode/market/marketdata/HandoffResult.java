package com.soliscode.market.marketdata;

/// Result of a `MarketDataHandoffGate.executeHandoff()` call.
public enum HandoffResult {

    /// Handoff completed successfully.
    OK,

    /// Handoff refused because standby lag exceeds the threshold.
    LAG_TOO_HIGH,

    /// Handoff refused because this instance is not the primary.
    NOT_PRIMARY
}
