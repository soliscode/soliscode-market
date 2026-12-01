/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixoe.plugins.fix50sp2standard;

import com.soliscode.market.api.fixoe.spi.OeDecimals;

import uk.co.real_logic.artio.util.AsciiBuffer;

/// Reads a number exactly, and never guesses one (the user's decision): a sign at most, digits, and one
/// decimal point at most. Letters, spaces, a second point, an exponent or a sign alone are
/// [#UNREADABLE]. Artio's parser takes `1.2.3` as 12.3 and `1e2` as 100.
final class Fix50Sp2Number {

    /// Not a number. No value or [OeDecimals] result is this.
    static final long UNREADABLE = Long.MIN_VALUE + 7;

    private static final long MAX_BEFORE_DIGIT = (Long.MAX_VALUE - 9) / 10;

    private Fix50Sp2Number() {
    }

    /// Reads a number into units of `10^-decimals`.
    ///
    /// @param buffer the message
    /// @param offset where the value starts
    /// @param length its length, more than 0
    /// @param decimals the decimals the result has
    /// @return the number, [#UNREADABLE], or why it cannot be held exactly ([OeDecimals])
    static long read(final AsciiBuffer buffer, final int offset, final int length, final int decimals) {
        final int end = offset + length;
        final byte first = buffer.getByte(offset);
        final int start = first == '-' || first == '+' ? offset + 1 : offset;
        int point = -1;
        for (int i = start; i < end; i++) {
            final byte b = buffer.getByte(i);
            if (b == '.' && point < 0) {
                point = i;
            } else if (b < '0' || b > '9') {
                return UNREADABLE;
            }
        }
        if (end - start - (point < 0 ? 0 : 1) < 1) {
            return UNREADABLE;
        }
        return value(buffer, start, end, point, first == '-', decimals);
    }

    /// The value of a number already checked. Zeros at the end of its decimals are not read, so
    /// however many there are it is not too large.
    private static long value(final AsciiBuffer buffer, final int start, final int end, final int point,
            final boolean negative, final int decimals) {
        int last = end;
        while (point >= 0 && last > point + 1 && buffer.getByte(last - 1) == '0') {
            last--;
        }
        long mantissa = 0;
        for (int i = start; i < last; i++) {
            if (i == point) {
                continue;
            }
            if (mantissa > MAX_BEFORE_DIGIT) {
                return OeDecimals.TOO_LARGE;
            }
            mantissa = mantissa * 10 + (buffer.getByte(i) - '0');
        }
        return OeDecimals.toFixedPoint(negative ? -mantissa : mantissa, point < 0 ? 0 : last - point - 1, decimals);
    }
}
