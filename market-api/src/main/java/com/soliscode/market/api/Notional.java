/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// The notional of an order or fill, for the risk limits (T-0289).
///
/// **Units.** A notional is in currency × 10,000 ([#CURRENCY_SCALE]), whatever the price scale:
/// $10,000,000 is 100,000,000,000. Every notional risk limit (`risk.max-order-notional`,
/// `risk.max-open-exposure`, `risk.max-firm-open-exposure`, `risk.max-daily-notional`) is in the
/// same units, so a limit keeps its meaning when the price scale changes.
///
/// **Formula.** `|quantity × price| × multiplier`, divided by 100 for [PriceBasis#PERCENT_OF_PAR],
/// rescaled from the price scale to the currency scale, and truncated. The magnitude is taken, so
/// a negative price counts like a positive one: exposure never lowers a running total.
///
/// **Overflow.** The product is computed in 128 bits ([Math#unsignedMultiplyHigh]), so an order
/// whose notional fits is computed exactly even when `quantity × price` alone would not fit a
/// `long`. A notional that does not fit is [#TOO_LARGE], and the caller refuses the order (fails
/// closed). Running totals add with [#add], which saturates at `Long.MAX_VALUE` rather than wrap.
///
/// Allocates nothing.
public final class Notional {

    /// The decimals of a notional: currency × 10,000.
    public static final int CURRENCY_DECIMALS = 4;

    /// 10^[#CURRENCY_DECIMALS].
    public static final long CURRENCY_SCALE = 10_000L;

    /// [#of] result: the notional does not fit in a `long`.
    public static final long TOO_LARGE = Long.MAX_VALUE;

    private static final int MAX_POW10 = 18;

    private Notional() {
    }

    /// The notional of `quantity` at `price`.
    ///
    /// @param quantity      the quantity (0 or more)
    /// @param price         the price, fixed-point with `priceDecimals` decimals
    /// @param priceDecimals the price scale's decimals (4 today: × 10,000)
    /// @param basis         what the price is a price of
    /// @param multiplier    the contract multiplier (1 or more)
    /// @return the notional in currency × 10,000, or [#TOO_LARGE]
    public static long of(final long quantity, final long price, final int priceDecimals,
            final PriceBasis basis, final long multiplier) {
        if (quantity < 0 || multiplier < 1 || priceDecimals < 0) {
            throw new IllegalArgumentException("quantity " + quantity + ", multiplier " + multiplier
                    + ", priceDecimals " + priceDecimals);
        }
        if (quantity == 0 || price == 0) {
            return 0L;
        }
        long magnitude = price == Long.MIN_VALUE ? Long.MIN_VALUE : Math.abs(price);
        // (hi, lo): the unsigned 128-bit product quantity × |price|.
        long lo = quantity * magnitude;
        long hi = Math.unsignedMultiplyHigh(quantity, magnitude);
        // ÷ 100 for a percent of par, then from the price scale to the currency scale.
        int down = priceDecimals - CURRENCY_DECIMALS + (basis == PriceBasis.PERCENT_OF_PAR ? 2 : 0);
        return multiplier == 1 ? scale(hi, lo, down) : multiplyAndScale(hi, lo, multiplier, down);
    }

    /// The unsigned 128-bit (hi, lo) × `multiplier`, still 128 bits, then [#scale]d.
    private static long multiplyAndScale(final long hi, final long lo, final long multiplier, final int down) {
        if (Math.unsignedMultiplyHigh(hi, multiplier) != 0L) {
            return TOO_LARGE;
        }
        long hiTimes = hi * multiplier;
        long carry = Math.unsignedMultiplyHigh(lo, multiplier);
        long newHi = hiTimes + carry;
        if (Long.compareUnsigned(newHi, hiTimes) < 0) {
            return TOO_LARGE;
        }
        return scale(newHi, lo * multiplier, down);
    }

    /// The unsigned 128-bit (hi, lo) ÷ 10^`down` (× 10^-`down` when `down` is negative), or [#TOO_LARGE].
    private static long scale(final long hi, final long lo, final int down) {
        if (down < 0) {
            if (-down > MAX_POW10 || hi != 0L) {
                return TOO_LARGE;
            }
            long scaled = lo * pow10(-down);
            if (lo < 0 || Math.unsignedMultiplyHigh(lo, pow10(-down)) != 0L || scaled < 0) {
                return TOO_LARGE;
            }
            return scaled;
        }
        return down == 0 ? requireFits(hi, lo) : divide(hi, lo, down);
    }

    /// The notional of `quantity` at `price` on the venue's price scale ([PriceScale], ADR 046).
    ///
    /// @param quantity   the quantity (0 or more)
    /// @param price      the price, at [PriceScale#DECIMALS] decimals
    /// @param basis      what the price is a price of
    /// @param multiplier the contract multiplier (1 or more)
    /// @return the notional in currency × 10,000, or [#TOO_LARGE]
    public static long of(final long quantity, final long price, final PriceBasis basis, final long multiplier) {
        return of(quantity, price, PriceScale.DECIMALS, basis, multiplier);
    }

    /// Adds two notionals or running totals (each 0 or more), saturating at `Long.MAX_VALUE`
    /// instead of wrapping.
    ///
    /// @param a a notional or total
    /// @param b a notional or total
    /// @return `a + b`, or `Long.MAX_VALUE` if that does not fit
    public static long add(final long a, final long b) {
        long sum = a + b;
        if (((a ^ sum) & (b ^ sum)) < 0) {
            return a < 0 ? Long.MIN_VALUE : Long.MAX_VALUE;
        }
        return sum;
    }

    /// The unsigned 128-bit value (hi, lo) divided by 10^`exp`, if the quotient fits a `long`.
    private static long divide(final long hi, final long lo, final int exp) {
        if (exp > MAX_POW10) {
            // Divide in two steps: 10^18, then the rest.
            long first = divideBy(hi, lo, pow10(MAX_POW10));
            if (first == TOO_LARGE) {
                return TOO_LARGE;
            }
            return first / pow10(exp - MAX_POW10);
        }
        return divideBy(hi, lo, pow10(exp));
    }

    /// The unsigned 128-bit value (hi, lo) divided by `divisor` (positive), if it fits a `long`.
    private static long divideBy(final long hi, final long lo, final long divisor) {
        if (Long.compareUnsigned(hi, divisor) >= 0) {
            return TOO_LARGE;
        }
        // Schoolbook division, one bit at a time; the remainder stays below `divisor` < 2^63.
        long remainder = hi;
        long quotient = 0L;
        for (int bit = 63; bit >= 0; bit--) {
            remainder = (remainder << 1) | ((lo >>> bit) & 1L);
            quotient <<= 1;
            if (Long.compareUnsigned(remainder, divisor) >= 0) {
                remainder -= divisor;
                quotient |= 1L;
            }
        }
        return quotient < 0 ? TOO_LARGE : quotient;
    }

    private static long requireFits(final long hi, final long lo) {
        return hi != 0L || lo < 0 ? TOO_LARGE : lo;
    }

    private static long pow10(final int exp) {
        long v = 1L;
        for (int i = 0; i < exp; i++) {
            v *= 10L;
        }
        return v;
    }
}
