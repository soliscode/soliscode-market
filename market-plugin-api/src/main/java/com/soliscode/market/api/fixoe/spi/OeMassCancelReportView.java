/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixoe.spi;

/// Read-only, protocol-neutral source view of an `OrderMassCancelReport (35=r)` (Feature 042
/// design §4.2): the answer to an `OrderMassCancelRequest (35=q)`, accepted or rejected, whichever
/// protocol the session speaks.
public interface OeMassCancelReportView {

    /// Returns the platform's id for the report, its own for each (`MassActionReportID (1369)`, in a
    /// dialect that has it).
    ///
    /// @return the report's id
    CharSequence massActionReportId();

    /// Returns `OrderID (37)` (`NONE`: a mass cancel names no order).
    ///
    /// @return `OrderID (37)`
    CharSequence orderId();

    /// Returns `ClOrdID (11)` of the mass cancel request. It is empty when the request had none or it
    /// is not known, and the dialect then MUST leave the field out.
    ///
    /// @return `ClOrdID (11)`
    CharSequence clOrdId();

    /// Returns `MassCancelRequestType (530)` of the request.
    ///
    /// @return `MassCancelRequestType (530)`
    char massCancelRequestType();

    /// Returns `MassCancelResponse (531)`: the request type when accepted, `0` when rejected.
    ///
    /// @return `MassCancelResponse (531)`
    char massCancelResponse();

    /// Returns whether a `MassCancelRejectReason (532)` applies (a rejected request).
    ///
    /// @return whether it applies
    boolean hasMassCancelRejectReason();

    /// Returns `MassCancelRejectReason (532)` (empty if absent).
    ///
    /// @return `MassCancelRejectReason (532)`
    CharSequence massCancelRejectReason();

    /// Returns whether a `TotalAffectedOrders (533)` applies (an accepted request).
    ///
    /// @return whether it applies
    boolean hasTotalAffectedOrders();

    /// Returns `TotalAffectedOrders (533)`.
    ///
    /// @return `TotalAffectedOrders (533)`
    int totalAffectedOrders();

    /// Returns whether a `Symbol (55)` applies (a mass cancel for one security).
    ///
    /// @return whether it applies
    boolean hasSymbol();

    /// Returns `Symbol (55)` (empty if absent).
    ///
    /// @return `Symbol (55)`
    CharSequence symbol();

    /// Returns whether a `Text (58)` applies.
    ///
    /// @return whether it applies
    boolean hasText();

    /// Returns `Text (58)` (empty if absent).
    ///
    /// @return `Text (58)`
    CharSequence text();

    /// Returns `TransactTime (60)` on the venue clock, in milliseconds since the epoch.
    ///
    /// @return `TransactTime (60)`
    long transactTimeMillis();
}
