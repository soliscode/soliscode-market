/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Controls which orders are accepted and how they are priced in the POST_CLOSE trading state.
/// Feature 016.
public enum PostCloseMode {
    /// Only orders at the official closing price are accepted.
    TRADE_AT_LAST,
    /// No new order entry is accepted in POST_CLOSE.
    NO_ENTRY
}
