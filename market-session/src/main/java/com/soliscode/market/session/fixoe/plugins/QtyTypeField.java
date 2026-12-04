/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixoe.plugins;

import com.soliscode.market.api.fixoe.spi.OeQtyType;

/// `QtyType (854)` as the FIX dialects read it (T-0483, Feature 040 §6.5): the wire values that
/// both FIX 4.4 and FIX 5.0 SP2 give the two types the venue takes. What a type means for an
/// instrument is the platform's.
public final class QtyTypeField {

    /// The bytes a dialect keeps of the field: one more than the longest value the platform reads
    /// (two digits), so that a longer one is never cut to a valid value.
    public static final int CAPACITY = 3;

    private QtyTypeField() {
    }

    /// Returns the type a value as sent stands for.
    ///
    /// @param raw the value as sent, at most [#CAPACITY] characters of it
    /// @return the type, [OeQtyType#UNKNOWN] for any other value
    public static OeQtyType of(final CharSequence raw) {
        if (!readable(raw)) {
            return OeQtyType.UNKNOWN;
        }
        int value = 0;
        for (int i = 0; i < raw.length(); i++) {
            value = value * 10 + (raw.charAt(i) - '0'); // a FIX int may have leading zeros: 01 is 1
        }
        return switch (value) {
            case 0 -> OeQtyType.UNITS;
            case 1 -> OeQtyType.CONTRACTS;
            default -> OeQtyType.UNKNOWN;
        };
    }

    /// Returns whether a value as sent is one or two digits, so a value the platform can name in a refusal.
    ///
    /// @param raw the value as sent, at most [#CAPACITY] characters of it
    /// @return whether it is one or two digits
    public static boolean readable(final CharSequence raw) {
        return PriceTypeField.readable(raw);
    }
}
