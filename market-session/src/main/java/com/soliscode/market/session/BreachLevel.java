/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import com.soliscode.market.api.BreachAction;

/// T-0587 (ADR 059, section 1) — one breach level of a firm-wide limit, as the start checks have
/// passed it.
///
/// @param at the threshold, as a percentage of the firm's resolved limit, 1 to 1,000: the level is
///        set when the firm's total is above it (strictly)
/// @param action what the level does while it is set; never [BreachAction#NONE]
/// @param gapNanos the throttle's gap in nanoseconds (`throttle` only); 0 otherwise
/// @param release how the level ends
/// @param releaseBelow with [Release#AUTO], the percentage at or below which the level ends; below
///        `at`. 0 with [Release#OPERATOR]
public record BreachLevel(int at, BreachAction action, long gapNanos, Release release, int releaseBelow) {

    /// How a level ends.
    public enum Release {
        /// By itself, when the total is at or below `release-below` (`alert` and `throttle` only).
        AUTO,
        /// By an operator's `BREACH_RELEASE`, or a raised limit (section 4).
        OPERATOR
    }
}
