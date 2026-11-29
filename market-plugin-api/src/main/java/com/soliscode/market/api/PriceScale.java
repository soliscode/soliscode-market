/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.math.BigDecimal;

import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/// The venue's price scale (ADR 046, T-0290): every price is an `int64` count of 10⁻⁹, so 1.0 is
/// [#UNIT] and every binary tick down to 1/512 is exact (1/256 is 3,906,250). This is the only
/// definition of the scale; every encoder, decoder and formatter uses it.
///
/// [#format] writes a price as a decimal without trailing zeros, the form it takes on FIX, in
/// settings, in admin REST and in the records the venue writes. [#parse] reads one back exactly,
/// refusing what cannot be held. Neither is on the order path's hot loop: the FIX encoders format
/// into their buffers without allocating ([#mantissa], [#exponent]).
@NullMarked
public final class PriceScale {

    /// The decimals of a price: 9.
    public static final int DECIMALS = 9;

    /// One currency unit (1.0) as a price: 10⁹.
    public static final long UNIT = 1_000_000_000L;

    private PriceScale() {
    }

    /// The decimals needed to write `price` without trailing zeros: 0 to [#DECIMALS].
    ///
    /// @param price a price
    /// @return its decimals
    public static int exponent(final long price) {
        int decimals = DECIMALS;
        long v = price;
        while (decimals > 0 && v % 10 == 0) {
            v /= 10;
            decimals--;
        }
        return decimals;
    }

    /// The digits of `price` with [#exponent] decimals: `price / 10^(DECIMALS - exponent)`.
    ///
    /// @param price a price
    /// @return the mantissa that, with [#exponent] decimals, is the price
    public static long mantissa(final long price) {
        long v = price;
        for (int d = DECIMALS; d > 0 && v % 10 == 0; d--) {
            v /= 10;
        }
        return v;
    }

    /// The price as a decimal without trailing zeros: `99.515625`, `100`, `-0.5`.
    ///
    /// @param price a price
    /// @return the decimal
    public static String format(final long price) {
        return BigDecimal.valueOf(mantissa(price), exponent(price)).toPlainString();
    }

    /// Appends the price as a decimal without trailing zeros ([#format]) without allocating.
    ///
    /// @param out   where to append
    /// @param price a price
    /// @return `out`
    public static StringBuilder appendTo(final StringBuilder out, final long price) {
        long abs = price;
        if (price < 0) {
            out.append('-');
            abs = price == Long.MIN_VALUE ? Long.MAX_VALUE : -price;
        }
        out.append(abs / UNIT);
        long frac = abs % UNIT;
        if (frac != 0L) {
            out.append('.');
            long divisor = UNIT;
            while (frac != 0L) {
                divisor /= 10L;
                out.append((char) ('0' + (int) (frac / divisor)));
                frac %= divisor;
            }
        }
        return out;
    }

    /// The price a decimal is, exactly.
    ///
    /// @param decimal a decimal such as `"0.00390625"` or `"100"`
    /// @return the price
    /// @throws IllegalArgumentException if it is not a decimal, has more than [#DECIMALS]
    ///         decimals, or is too large to hold
    public static long parse(final String decimal) {
        BigDecimal value;
        try {
            value = new BigDecimal(decimal.trim());
        } catch (final NumberFormatException e) {
            throw new IllegalArgumentException("not a decimal: " + decimal, e);
        }
        BigDecimal units = value.movePointRight(DECIMALS);
        try {
            return units.stripTrailingZeros().scale() > 0 ? fail(decimal) : units.longValueExact();
        } catch (final ArithmeticException e) {
            throw new IllegalArgumentException(decimal + " is too large to hold as a price", e);
        }
    }

    /// [#parse], or `null` for `null`.
    ///
    /// @param decimal a decimal, or `null`
    /// @return the price, or `null`
    public static @Nullable Long parseNullable(final @Nullable String decimal) {
        return decimal == null || decimal.isBlank() ? null : parse(decimal);
    }

    /// The price as a `BigDecimal` (exact), for a JDBC `DECIMAL` column.
    ///
    /// @param price a price
    /// @return the decimal
    public static BigDecimal toBigDecimal(final long price) {
        return BigDecimal.valueOf(price, DECIMALS).stripTrailingZeros();
    }

    private static long fail(final String decimal) {
        throw new IllegalArgumentException(decimal + " has more than " + DECIMALS + " decimals");
    }
}
