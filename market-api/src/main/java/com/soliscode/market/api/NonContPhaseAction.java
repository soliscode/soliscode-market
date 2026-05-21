package com.soliscode.market.api;

/// Action taken for peg orders during non-continuous trading phases. Feature 025.
public enum NonContPhaseAction {
    /// Hold the peg order dormant during the non-continuous phase; reactivate on return to continuous.
    HOLD_DORMANT,
    /// Reject the peg order when the instrument is in a non-continuous phase.
    REJECT
}
