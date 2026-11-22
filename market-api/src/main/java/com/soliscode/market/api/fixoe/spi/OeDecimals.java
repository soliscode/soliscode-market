/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixoe.spi;

import com.soliscode.market.api.PriceScale;

/// Exact conversion of a decoded FIX decimal (a mantissa and a count of decimal places) into the
/// venue's fixed-point units, and the reject texts for a value the venue cannot hold (T-0288).
///
/// A price or quantity is never truncated or rounded: a value with more decimals than the venue
/// holds, or too large for a `long` once scaled, is reported, and the platform rejects the
/// message with the matching text. Real markets do the same: they refuse what they cannot hold,
/// and never change what the client sent.
///
/// The conversion allocates nothing; only the reject texts do, on the reject path.
public final class OeDecimals {

    /// The decimals the venue holds in a price ([PriceScale#DECIMALS], ADR 046).
    public static final int PRICE_DECIMALS = PriceScale.DECIMALS;

    /// [#toFixedPoint] result: the value has more decimals than requested.
    public static final long INEXACT = Long.MIN_VALUE;

    /// [#toFixedPoint] result: the value is too large to hold once scaled.
    public static final long TOO_LARGE = Long.MIN_VALUE + 1;

    /// The reject text for a peg offset that is not a whole number of ticks (Feature 025,
    /// Rule PEG-2).
    public static final String PEG_OFFSET_NOT_WHOLE_TICKS = "Peg offset must be a whole number of ticks";

    /// The largest power of ten a `long` holds.
    private static final int MAX_POW10 = 18;

    private OeDecimals() {
    }

    /// Converts `mantissa x 10^-scale` exactly into units of `10^-decimals`.
    ///
    /// @param mantissa the decimal's digits
    /// @param scale    its number of decimal places (0 or more)
    /// @param decimals the decimals the result holds (0 for a whole quantity)
    /// @return the value in units of `10^-decimals`, or [#INEXACT] if it has more decimals than
    ///         that, or [#TOO_LARGE] if it does not fit (a result at or below [#TOO_LARGE] is
    ///         reported as too large)
    public static long toFixedPoint(final long mantissa, final int scale, final int decimals) {
        if (scale == decimals) {
            return checked(mantissa);
        }
        if (scale < decimals) {
            int exp = decimals - scale;
            if (exp > MAX_POW10) {
                return mantissa == 0L ? 0L : TOO_LARGE;
            }
            try {
                return checked(Math.multiplyExact(mantissa, pow10(exp)));
            } catch (final ArithmeticException e) {
                return TOO_LARGE;
            }
        }
        int exp = scale - decimals;
        if (exp > MAX_POW10) {
            return mantissa == 0L ? 0L : INEXACT;
        }
        long divisor = pow10(exp);
        if (mantissa % divisor != 0L) {
            return INEXACT;
        }
        return checked(mantissa / divisor);
    }

    /// Whether a [#toFixedPoint] result is a value, not [#INEXACT] or [#TOO_LARGE].
    ///
    /// @param result the result
    /// @return `true` for a value
    public static boolean isValue(final long result) {
        return result > TOO_LARGE;
    }

    /// The reject text for a price with more decimals than the venue holds, e.g.
    /// `Price 99.5156251 has more decimals than the venue's 9`.
    ///
    /// @param field the field's FIX name
    /// @param value the value as sent
    /// @return the text
    public static String tooManyDecimals(final String field, final CharSequence value) {
        return field + " " + value + " has more decimals than the venue's " + PRICE_DECIMALS;
    }

    /// The reject text for a value too large for the venue to hold.
    ///
    /// @param field the field's FIX name
    /// @param value the value as sent
    /// @return the text
    public static String tooLarge(final String field, final CharSequence value) {
        return field + " " + value + " is too large for the venue to hold";
    }

    /// The reject text for a quantity that is not a whole number.
    ///
    /// @param field the field's FIX name
    /// @param value the value as sent
    /// @return the text
    public static String notWhole(final String field, final CharSequence value) {
        return field + " " + value + " is not a whole number";
    }

    private static long checked(final long value) {
        return value <= TOO_LARGE ? TOO_LARGE : value;
    }

    private static long pow10(final int exp) {
        long v = 1L;
        for (int i = 0; i < exp; i++) {
            v *= 10L;
        }
        return v;
    }
}
