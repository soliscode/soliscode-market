/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// RFQ quote-window close strategy (Feature 027 / Feature 033).
///
/// Promoted to `market-api` (T-0161) from the app-layer
/// `RfqProperties.QuoteWindow.WindowType` so it can be a group-able field on
/// [InstrumentGroup] and resolved per-instrument through
/// `InstrumentEffectiveConfigResolver`. The app-layer enum maps onto this
/// one at the configuration boundary.
public enum RfqWindowType {
    /// Fixed timer.
    TIMER,
    /// Close when the minimum number of dealers have quoted.
    MIN_DEALER,
    /// Requester controls the close.
    REQUESTER_CLOSE,
    /// Close on first response.
    FIRST_RESPONSE
}
