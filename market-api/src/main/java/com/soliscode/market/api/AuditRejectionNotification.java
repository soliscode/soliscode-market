/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Session-layer rejection record for Feature 028 rejection log.
///
/// Produced by the session layer when a pre-trade check rejects an order.
/// Consumed by the audit module to write rejection records.
public interface AuditRejectionNotification {

    /// The order identity assigned by the session layer.
    ///
    /// @return the order ID
    long orderId();

    /// The client order identity from FIX tag 11.
    ///
    /// @return the client order ID
    String clOrdId();

    /// Nanosecond timestamp when the rejection decision was made.
    ///
    /// @return the receipt timestamp in nanoseconds
    long receiptTimestampNs();

    /// Human-readable rejection reason code.
    ///
    /// @return the rejection reason
    String rejectReason();
}
