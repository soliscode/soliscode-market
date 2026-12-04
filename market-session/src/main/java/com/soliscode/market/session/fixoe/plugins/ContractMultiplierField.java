/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixoe.plugins;

/// `ContractMultiplier (231)` on an order, as the FIX dialects read it (T-0483, Feature 040 §6.5): a
/// decimal number, which the platform compares with the instrument's contract multiplier.
public final class ContractMultiplierField {

    /// The bytes a dialect keeps of the field: one more than the longest value it reads (20 characters),
    /// so that a longer one is unreadable and never cut to another value.
    public static final int CAPACITY = 21;

    private static final int MAX_LENGTH = CAPACITY - 1;

    private ContractMultiplierField() {
    }

    /// Returns whether a value as sent is a decimal number: digits, then optionally a point and digits,
    /// at most 20 characters. A sign, an exponent, an empty value or a lone point is not.
    ///
    /// @param raw the value as sent, at most [#CAPACITY] characters of it
    /// @return whether it is a decimal number the platform can read
    public static boolean readable(final CharSequence raw) {
        int n = raw.length();
        if (n < 1 || n > MAX_LENGTH) {
            return false;
        }
        int point = -1;
        for (int i = 0; i < n; i++) {
            char c = raw.charAt(i);
            if (c == '.' && point < 0) {
                point = i;
            } else if (c < '0' || c > '9') {
                return false;
            }
        }
        return point != 0 && point != n - 1;
    }

    /// Returns whether a readable value is exactly a multiplier: its integer part equal to it and its
    /// fraction, if any, all zeros.
    ///
    /// @param raw a value for which [#readable] is `true`
    /// @param multiplier the instrument's contract multiplier, 1 or more
    /// @return whether the value is that multiplier
    public static boolean equalsMultiplier(final CharSequence raw, final long multiplier) {
        int n = raw.length();
        int i = 0;
        while (i < n - 1 && raw.charAt(i) == '0' && raw.charAt(i + 1) != '.') {
            i++; // leading zeros
        }
        long value = 0;
        for (; i < n && raw.charAt(i) != '.'; i++) {
            int digit = raw.charAt(i) - '0';
            if (value > (Long.MAX_VALUE - digit) / 10) {
                return false; // larger than any multiplier the venue holds
            }
            value = value * 10 + digit;
        }
        for (i++; i < n; i++) {
            if (raw.charAt(i) != '0') {
                return false;
            }
        }
        return value == multiplier;
    }
}
