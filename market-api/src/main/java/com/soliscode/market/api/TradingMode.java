/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Per-instrument execution mode controlling which execution paths accept orders.
public enum TradingMode {
    /// Only CLOB order entry is accepted.
    ORDER,
    /// Only RFQ trading is accepted.
    RFQ,
    /// Both CLOB order entry and RFQ trading are accepted.
    BOTH
}
