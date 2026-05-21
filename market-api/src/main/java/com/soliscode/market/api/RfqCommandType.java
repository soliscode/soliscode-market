package com.soliscode.market.api;

/// Discriminator for RfqCommand subtypes.
public enum RfqCommandType {
    /// Quote request from requester (FIX 35=R).
    QUOTE_REQUEST(1),
    /// Quote from dealer (FIX 35=S).
    QUOTE(2),
    /// Quote cancel from dealer (FIX 35=Z).
    QUOTE_CANCEL(3),
    /// Quote response from requester (FIX 35=AJ).
    QUOTE_RESPONSE(4),
    /// Synthetic timer expiry (no FIX origin).
    TIMER_EXPIRY(5);

    private final int wireValue;

    RfqCommandType(final int wireValueArg) {
        this.wireValue = wireValueArg;
    }

    /// Returns the SBE wire value for this RFQ command type.
    ///
    /// @return the wire value
    public int wireValue() {
        return wireValue;
    }
}
