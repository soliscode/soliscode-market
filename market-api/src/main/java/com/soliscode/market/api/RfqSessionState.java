/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// RFQ session lifecycle state.
public enum RfqSessionState {
    /// RFQ is open and accepting dealer quotes.
    OPEN,
    /// Quotes have been presented to the requester.
    QUOTES_PRESENTED,
    /// Requester is negotiating with a dealer.
    NEGOTIATING,
    /// RFQ completed with a trade execution.
    EXECUTED,
    /// RFQ expired without execution.
    EXPIRED,
    /// RFQ cancelled by requester or system.
    CANCELLED
}
