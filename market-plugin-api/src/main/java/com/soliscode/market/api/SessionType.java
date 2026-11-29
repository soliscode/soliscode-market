/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import org.jspecify.annotations.NullMarked;

/// Classification of FIX session function. Canonical definition used by
/// `MembershipService.Session` entities; the session-layer
/// `SessionRegistry.SessionType` (Phase 1) mirrors these constants and
/// converts via `valueOf(name())` at the listener boundary.
@NullMarked
public enum SessionType {
    /// Order entry session (CLIENT → MARKET for `NewOrderSingle` etc.).
    ORDER_ENTRY,
    /// Market data subscription session.
    MARKET_DATA,
    /// Drop copy session — receives `ExecutionReport`s for audit clients.
    DROP_COPY,
    /// RFQ session — quote request / response flow.
    RFQ
}
