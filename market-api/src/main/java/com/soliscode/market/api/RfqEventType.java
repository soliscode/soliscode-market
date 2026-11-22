/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Discriminator for RfqEvent subtypes.
public enum RfqEventType {
    /// Broadcast of a new quote request to eligible dealers.
    QUOTE_REQUEST_BROADCAST(1),
    /// Status update on a dealer quote.
    QUOTE_STATUS_UPDATE(2),
    /// Quote presented to the requester for selection.
    QUOTE_PRESENTED(3),
    /// Trade executed from an accepted quote.
    TRADE_EXECUTED(4),
    /// RFQ session cancelled by requester or system.
    RFQ_CANCELLED(5),
    /// Dealer quote expired.
    QUOTE_EXPIRED(6);

    private final int wireValue;

    RfqEventType(final int wireValueArg) {
        this.wireValue = wireValueArg;
    }

    /// Returns the SBE wire value for this RFQ event type.
    ///
    /// @return the wire value
    public int wireValue() {
        return wireValue;
    }
}
