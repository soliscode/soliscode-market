/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixoe.plugins;

import com.soliscode.market.api.fixoe.spi.OePriceType;

/// `PriceType (423)` as the FIX dialects read it (T-0482, Feature 040 §6.4): the wire values that
/// both FIX 4.4 and FIX 5.0 SP2 give the four types the venue takes. What a type means for an
/// instrument is the platform's.
public final class PriceTypeField {

    /// The bytes a dialect keeps of the field: one more than the longest value the platform reads
    /// (two digits), so that a longer one is never cut to a valid value.
    public static final int CAPACITY = 3;

    private PriceTypeField() {
    }

    /// Returns the type a value as sent stands for.
    ///
    /// @param raw the value as sent, at most [#CAPACITY] characters of it
    /// @return the type, [OePriceType#UNKNOWN] for any other value
    public static OePriceType of(final CharSequence raw) {
        if (raw.length() != 1) {
            return OePriceType.UNKNOWN;
        }
        return switch (raw.charAt(0)) {
            case '1' -> OePriceType.PERCENTAGE;
            case '2' -> OePriceType.PER_UNIT;
            case '4' -> OePriceType.DISCOUNT;
            case '5' -> OePriceType.PREMIUM;
            default -> OePriceType.UNKNOWN;
        };
    }

    /// Returns whether a value as sent is one or two digits, so a value the platform can name in a refusal.
    ///
    /// @param raw the value as sent, at most [#CAPACITY] characters of it
    /// @return whether it is one or two digits
    public static boolean readable(final CharSequence raw) {
        int n = raw.length();
        if (n < 1 || n > 2) {
            return false;
        }
        for (int i = 0; i < n; i++) {
            char c = raw.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }
}
