/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.jspecify.annotations.Nullable;

/// The ranges of the throttle's settings (Feature 027, "Configuration"), checked at boot and on a
/// runtime change (Rules RL-3, RL-19).
public final class RateLimitRanges {

    private RateLimitRanges() {
    }

    /// Why an integer setting that must be at least 1 is refused, or `null` if it is accepted.
    ///
    /// @param field the field's name, for the message
    /// @param value the value
    /// @return the reason, or `null`
    public static @Nullable String atLeastOne(final String field, final long value) {
        return value >= 1 ? null : field + " must be at least 1; got " + value;
    }

    /// Why a warning threshold is refused, or `null` if it is accepted: `0`, or greater than 0 and
    /// less than 100.
    ///
    /// @param field the field's name, for the message
    /// @param value the value
    /// @return the reason, or `null`
    public static @Nullable String warningThreshold(final String field, final double value) {
        return value == 0.0 || (value > 0.0 && value < 100.0) ? null
                : field + " must be 0, or greater than 0 and less than 100; got " + value;
    }

    /// Why a message weight is refused, or `null` if it is accepted: a decimal of at least 0.
    ///
    /// @param field the field's name, for the message
    /// @param value the value
    /// @return the reason, or `null`
    public static @Nullable String weight(final String field, final double value) {
        return value >= 0.0 && Double.isFinite(value) ? null : field + " must be 0 or more; got " + value;
    }
}
