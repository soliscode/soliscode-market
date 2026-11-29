/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixoe.spi;

/// Dialect-agnostic execution-report `OrdStatus` the platform computes; the plugin
/// maps it to its dialect's `OrdStatus (39)` wire value (F-040 / ADR-036).
public enum OeOrdStatus {
    /// On the book, no fills.
    NEW,
    /// Partially filled, remainder resting.
    PARTIALLY_FILLED,
    /// Fully filled.
    FILLED,
    /// Cancelled.
    CANCELLED,
    /// Rejected.
    REJECTED,
    /// Replaced.
    REPLACED,
    /// Expired.
    EXPIRED,
    /// Suspended.
    SUSPENDED
}
