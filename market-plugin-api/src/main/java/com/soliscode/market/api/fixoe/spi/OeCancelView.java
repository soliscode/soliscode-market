/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixoe.spi;

import org.jspecify.annotations.Nullable;

/// Read-only, dialect-agnostic view of a decoded `OrderCancelRequest (35=F)`
/// (F-040 / ADR-036). The platform resolves `origClOrdId` to the resting order via
/// `OrderContextStore`.
public interface OeCancelView {

    /// Returns `ClOrdID (11)` — the id of this cancel request.
    ///
    /// @return `ClOrdID (11)` — the id of this cancel request
    CharSequence clOrdId();

    /// Returns `OrigClOrdID (41)` — the id of the order being cancelled.
    ///
    /// @return `OrigClOrdID (41)` — the id of the order being cancelled
    CharSequence origClOrdId();

    /// Returns `Symbol (55)`.
    ///
    /// @return `Symbol (55)`
    CharSequence symbol();

    /// Feature 041: `SecurityID (48)`, an alternative to `Symbol (55)`; empty when absent.
    ///
    /// @return the security id, or empty
    CharSequence securityId();

    /// Feature 041: `SecurityIDSource (22)`, the scheme `SecurityID` belongs to; empty when absent.
    ///
    /// @return the source's FIX value, or empty
    CharSequence securityIdSource();

    /// Returns what the dialect finds wrong with the request. The platform refuses a request with a
    /// problem, once it has found that the order it names can be cancelled, and the order is not changed.
    ///
    /// @return the problem, or `null` when there is none
    @Nullable OeRequestProblem problem();
}
