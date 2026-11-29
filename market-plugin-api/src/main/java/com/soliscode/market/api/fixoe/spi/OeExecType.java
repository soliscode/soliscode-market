/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixoe.spi;

/// Dialect-agnostic execution-report `ExecType` the platform computes from a
/// matching event; the plugin maps it to its dialect's `ExecType (150)` wire value
/// (F-040 / ADR-036). Decoupling the domain meaning from the wire char lets a
/// dialect (e.g. FIX 4.2's older `ExecTransType` model) own its own encoding.
public enum OeExecType {
    /// Order accepted onto the book.
    NEW,
    /// A fill / partial fill.
    TRADE,
    /// Order cancelled.
    CANCELLED,
    /// Order rejected.
    REJECTED,
    /// Order replaced (cancel/replace accepted).
    REPLACED,
    /// Order expired (TIF / trading-session driven).
    EXPIRED,
    /// A previously reported trade was busted.
    TRADE_CANCEL,
    /// A previously reported trade was corrected.
    TRADE_CORRECT,
    /// Order suspended (held pending a gate).
    SUSPENDED,
    /// An order-status report (answer to a status request; no state change).
    ORDER_STATUS
}
