/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.BreachAction;

/// T-0587 (ADR 059, sections 2 and 3) — the whole state of a firm's breach levels of one limit, as a
/// `BREACH_LEVEL` command states it: every value a gateway acts on.
///
/// @param bits the limit's active levels, a bit for each level of the list
/// @param action the strongest action among them
/// @param gapNanos the largest gap among the active `throttle` levels; 0 if none
/// @param operatorLimit the highest limit under which any active `operator` level was set; 0 if none
/// @param digest the digest of the list that the bits index
public record BreachState(long bits, BreachAction action, long gapNanos, long operatorLimit, long digest) {

    /// No active level, under no list.
    public static final BreachState NONE = new BreachState(0L, BreachAction.NONE, 0L, 0L, 0L);

    /// Whether no level is active.
    ///
    /// @return `true` when no bit is set and there is no action
    public boolean isNone() {
        return bits == 0L && action == BreachAction.NONE;
    }

    /// The state that a shard's last record states.
    ///
    /// @param reported the record, or `null` when the shard holds no level
    /// @return the state
    public static BreachState of(final LogBlocks.@Nullable Breach reported) {
        return reported == null ? NONE : new BreachState(reported.bits(), reported.action(), reported.gapNanos(),
                reported.operatorLimit(), reported.digest());
    }

    /// Whether a shard's last record states this state: a shard that holds no level states a state
    /// with none, whatever its digest (a gateway forgets a state with no level).
    ///
    /// @param reported the record, or `null` when the shard holds none
    /// @return `true` if so
    public boolean reportedBy(final LogBlocks.@Nullable Breach reported) {
        if (reported == null || (reported.bits() == 0L && reported.action() == BreachAction.NONE)) {
            return isNone();
        }
        return reported.bits() == bits && reported.action() == action && reported.gapNanos() == gapNanos
                && reported.operatorLimit() == operatorLimit && reported.digest() == digest;
    }
}
