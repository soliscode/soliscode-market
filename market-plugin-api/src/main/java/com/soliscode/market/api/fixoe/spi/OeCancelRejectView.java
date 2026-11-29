/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixoe.spi;

/// Read-only, dialect-agnostic source view of an `OrderCancelReject (35=9)` (F-040
/// / ADR-036). Emitted when a `35=F` / `35=G` cannot be applied.
public interface OeCancelRejectView {

    /// Returns `OrderID (37)` (`NONE` when the order is unknown).
    ///
    /// @return `OrderID (37)` (`NONE` when the order is unknown)
    CharSequence orderId();

    /// Returns `ClOrdID (11)` of the rejected cancel/replace request.
    ///
    /// @return `ClOrdID (11)` of the rejected cancel/replace request
    CharSequence clOrdId();

    /// Returns `OrigClOrdID (41)` referenced by the request.
    ///
    /// @return `OrigClOrdID (41)` referenced by the request
    CharSequence origClOrdId();

    /// Returns domain order status of the target order.
    ///
    /// @return domain order status of the target order
    OeOrdStatus ordStatus();

    /// Returns whether the reject responds to a cancel or a cancel/replace.
    ///
    /// @return whether the reject responds to a cancel (`true`) or a
    ///         cancel/replace (`false`) — maps to `CxlRejResponseTo (434)`
    boolean responseToCancel();

    /// Returns `CxlRejReason (102)` code.
    ///
    /// @return `CxlRejReason (102)` code
    int cancelRejectReason();

    /// Returns `Text (58)` describing the reject (empty if absent).
    ///
    /// @return `Text (58)` describing the reject (empty if absent)
    CharSequence text();

    /// Returns whether the request carried a `ClOrdID (11)`.
    ///
    /// @return whether the request carried a `ClOrdID (11)`
    boolean hasClOrdId();

    /// Returns whether the request carried an `OrigClOrdID (41)`.
    ///
    /// @return whether the request carried an `OrigClOrdID (41)`
    boolean hasOrigClOrdId();

    /// Returns whether a `Text (58)` applies.
    ///
    /// @return whether a `Text (58)` applies
    boolean hasText();
}
