/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import org.jspecify.annotations.Nullable;

/// What passing a breach level of a firm-wide limit does (T-0587, ADR 059, section 1), ordered from
/// the weakest to the strongest: a firm's effective action is the strongest of its levels. A
/// [CommandType#BREACH_LEVEL] carries the limit's action in `orderType` as [#wireValue].
public enum BreachAction {
    /// No active level.
    NONE(0),
    /// A warning: nothing on the order path.
    ALERT(1),
    /// A minimum gap between the firm's requests that are not cancels.
    THROTTLE(2),
    /// New orders and replaces are refused; cancels go through.
    REJECT_NEW(3),
    /// As [#REJECT_NEW], and the firm's open orders are cancelled.
    CANCEL_ALL(4),
    /// Every request is refused, and the firm's open orders are cancelled.
    HALT(5);

    /// Indexed by wire value.
    private static final BreachAction[] BY_WIRE = {NONE, ALERT, THROTTLE, REJECT_NEW, CANCEL_ALL, HALT};

    private final int wireValue;

    BreachAction(final int wireValueArg) {
        this.wireValue = wireValueArg;
    }

    /// Returns the wire value, which also orders the actions (a higher value is stronger).
    ///
    /// @return the wire value in `[0, 5]`
    public int wireValue() {
        return wireValue;
    }

    /// Whether the action cancels the firm's open orders: [#CANCEL_ALL] or [#HALT].
    ///
    /// @return `true` for a cancelling action
    public boolean isCancelling() {
        return this == CANCEL_ALL || this == HALT;
    }

    /// Whether the action refuses new orders: [#REJECT_NEW] or stronger.
    ///
    /// @return `true` when new orders are refused
    public boolean refusesNew() {
        return wireValue >= REJECT_NEW.wireValue;
    }

    /// Inverse of [#wireValue]. Allocates nothing.
    ///
    /// @param wire a wire value
    /// @return the action, or `null` if unrecognised
    public static @Nullable BreachAction fromWireValue(final long wire) {
        if (wire < 0 || wire >= BY_WIRE.length) {
            return null;
        }
        return BY_WIRE[(int) wire];
    }
}
