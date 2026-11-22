/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixoe.spi;

/// Read-only, dialect-agnostic view of a decoded `OrderCancelReplaceRequest (35=G)` (F-040 /
/// ADR-036): the replacement order's fields, as [OeNewOrderView], plus the `OrigClOrdID (41)` of
/// the order being replaced. The platform resolves that order in the order-context store and
/// falls back to its values for fields the request omits.
public interface OeCancelReplaceView extends OeNewOrderView {

    /// Returns `OrigClOrdID (41)`: the id of the order being replaced (empty if absent).
    ///
    /// @return `OrigClOrdID (41)`: the id of the order being replaced (empty if absent)
    CharSequence origClOrdId();
}
