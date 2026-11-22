/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.util.Objects;

/// A clearing/trading account at a firm.
///
/// Accounts are the per-book risk ledger. FIX orders carry an `Account` tag
/// (tag 1) that maps to an integer `accountId`; fills post to the account.
/// Per-account risk overrides live on this record; non-positive values are
/// treated as "no override" and fall through to firm / venue levels.
///
/// Ingress-validated and runtime-mutable via `MembershipService.createAccount`
/// / `updateAccount` / `closeAccount`.
///
/// **Risk override semantics.**
/// Per-account risk overrides are declared here but **not yet consulted** by
/// `LimitResolver` — the fields ship with Phase 3b for schema stability; a
/// later phase threads them into the resolver's precedence chain. Non-positive
/// (zero or negative) values mean "no override at this level."
///
/// @param id              stable account identifier
/// @param firmId          owning firm
/// @param name            FIX Account tag value (tag 1) — e.g. "BOOK-ALPHA"
/// @param closed          true once `CLOSE_ACCOUNT` has been applied; closed
///                        accounts stay in the registry for audit but reject
///                        new-order posting
/// @param maxOrderNotional     per-order notional cap (0 = no override)
/// @param maxOpenExposure      open-order exposure cap (0 = no override)
/// @param maxNetLongPosition   net long limit (0 = no override)
/// @param maxNetShortPosition  net short limit (0 = no override)
/// @param maxGrossPosition     gross position limit (0 = no override)
/// @param maxDailyQty          daily traded quantity cap (0 = no override)
/// @param maxDailyNotional     daily traded notional cap (0 = no override)
/// @param createdAtNanos       wall-clock nanos of creation (0 for YAML seed)
/// @param updatedAtNanos       wall-clock nanos of the most recent mutation
public record Account(
        int id,
        int firmId,
        String name,
        boolean closed,
        long maxOrderNotional,
        long maxOpenExposure,
        long maxNetLongPosition,
        long maxNetShortPosition,
        long maxGrossPosition,
        long maxDailyQty,
        long maxDailyNotional,
        long createdAtNanos,
        long updatedAtNanos
) {

    /// Compact constructor validating identity and firm linkage.
    public Account {
        if (id <= 0) {
            throw new IllegalArgumentException("account id must be positive: " + id);
        }
        if (firmId <= 0) {
            throw new IllegalArgumentException("account firmId must be positive: " + firmId);
        }
        Objects.requireNonNull(name, "account name");
        if (name.isBlank()) {
            throw new IllegalArgumentException("account name must not be blank");
        }
    }

    /// Returns a copy of this account marked as closed and stamped with the
    /// given timestamp.
    ///
    /// @param timestampNanos wall-clock nanos of the close event
    /// @return closed copy
    public Account withClosed(final long timestampNanos) {
        return new Account(
                id, firmId, name, true,
                maxOrderNotional, maxOpenExposure,
                maxNetLongPosition, maxNetShortPosition, maxGrossPosition,
                maxDailyQty, maxDailyNotional,
                createdAtNanos, timestampNanos);
    }
}
