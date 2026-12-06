/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

/// T-0587 (ADR 059, sections 2 and 4) — one evaluation of a firm's breach levels of one limit: which
/// levels are set and cleared, given the levels active before, the firm's total and its limit now.
///
/// - A level that is not active is set when the total is **above** `at` % of the limit (strictly).
/// - An `auto` level is cleared when the total is at or below `release-below` % of the limit.
/// - An `operator` level is cleared only by a raised limit: the limit now is higher than the highest
///   limit under which any active `operator` level was set, and the total is at or below the level's
///   own `at` % of the limit now. A fall of the total with the limit unchanged is not a release; an
///   operator's release is the decider's ([BreachDecider#release]).
/// - A firm with no resolved limit (0 or less) has no levels for it: every level is cleared.
///
/// The comparisons are exact: `total × 100` against `percent × limit`, in 128 bits.
public final class BreachEvaluation {

    private static final long PERCENT = 100L;

    private BreachEvaluation() {
    }

    /// The outcome of an evaluation.
    ///
    /// @param bits the active levels after it
    /// @param operatorLimit the highest limit under which any active `operator` level was set; 0
    ///        when none is active
    public record Outcome(long bits, long operatorLimit) {
    }

    /// Evaluates a list.
    ///
    /// @param list the list that the bits index
    /// @param bits the active levels before
    /// @param operatorLimit the highest limit under which an active `operator` level was set before
    /// @param total the firm's total now: its own count plus the other producers' shares
    /// @param limit the firm's resolved limit now; 0 or less for none
    /// @return the active levels after, and the limit carried for the `operator` ones
    public static Outcome evaluate(final BreachLevelList list, final long bits, final long operatorLimit,
            final long total, final long limit) {
        if (limit <= 0L || list.isEmpty()) {
            return new Outcome(0L, 0L);
        }
        boolean raised = limit > operatorLimit;
        long after = 0L;
        boolean operatorSetNow = false;
        for (int i = 0; i < list.size(); i++) {
            BreachLevel level = list.level(i);
            long bit = 1L << i;
            boolean active = (bits & bit) != 0L;
            if (active) {
                boolean cleared = level.release() == BreachLevel.Release.AUTO
                        ? !above(total, level.releaseBelow(), limit)
                        : raised && !above(total, level.at(), limit);
                if (!cleared) {
                    after |= bit;
                }
            } else if (above(total, level.at(), limit)) {
                after |= bit;
                operatorSetNow |= level.release() == BreachLevel.Release.OPERATOR;
            }
        }
        long operatorAfter = 0L;
        if ((after & list.operatorMask()) != 0L) {
            long kept = (after & bits & list.operatorMask()) != 0L ? operatorLimit : 0L;
            operatorAfter = operatorSetNow ? Math.max(kept, limit) : kept;
        }
        return new Outcome(after, operatorAfter);
    }

    /// Whether `total` is above `percent` % of `limit`: `total × 100 > percent × limit`, exactly.
    ///
    /// @param total the total, not negative
    /// @param percent the percentage, not negative
    /// @param limit the limit, positive
    /// @return `true` if strictly above
    static boolean above(final long total, final long percent, final long limit) {
        long t = Math.max(0L, total);
        long highLeft = Math.multiplyHigh(t, PERCENT);
        long lowLeft = t * PERCENT;
        long highRight = Math.multiplyHigh(percent, limit);
        long lowRight = percent * limit;
        if (highLeft != highRight) {
            return highLeft > highRight;
        }
        return Long.compareUnsigned(lowLeft, lowRight) > 0;
    }
}
