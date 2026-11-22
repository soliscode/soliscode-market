/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Arithmetic on a signed 128-bit sum held as two `long`s, `hi` and `lo` (T-0290): an order's
/// cumulative `quantity × price`, from which its AvgPx is computed. At the price scale of 10⁹ the
/// sum outgrows a `long` once the quantity passes about 9 × 10⁷ at a price of 100.
///
/// The value is `hi × 2⁶⁴ + (lo as unsigned)`. Allocates nothing.
public final class WideSum {

    private WideSum() {
    }

    /// The high word of `quantity × price` (signed).
    ///
    /// @param quantity a quantity
    /// @param price    a price
    /// @return the high 64 bits of the 128-bit product
    public static long productHi(final long quantity, final long price) {
        return Math.multiplyHigh(quantity, price);
    }

    /// The low word of `quantity × price`.
    ///
    /// @param quantity a quantity
    /// @param price    a price
    /// @return the low 64 bits of the 128-bit product
    public static long productLo(final long quantity, final long price) {
        return quantity * price;
    }

    /// The high word of `(aHi, aLo) + (bHi, bLo)`.
    ///
    /// @param aHi the first value's high word
    /// @param aLo the first value's low word
    /// @param bHi the second value's high word
    /// @param bLo the second value's low word
    /// @return the sum's high word
    public static long addHi(final long aHi, final long aLo, final long bHi, final long bLo) {
        long lo = aLo + bLo;
        long carry = Long.compareUnsigned(lo, aLo) < 0 ? 1L : 0L;
        return aHi + bHi + carry;
    }

    /// The low word of `(aHi, aLo) + (bHi, bLo)`.
    ///
    /// @param aLo the first value's low word
    /// @param bLo the second value's low word
    /// @return the sum's low word
    public static long addLo(final long aLo, final long bLo) {
        return aLo + bLo;
    }

    /// The high word of `-(hi, lo)`.
    ///
    /// @param hi the high word
    /// @param lo the low word
    /// @return the negation's high word
    public static long negateHi(final long hi, final long lo) {
        return lo == 0L ? -hi : ~hi;
    }

    /// The low word of `-(hi, lo)`.
    ///
    /// @param lo the low word
    /// @return the negation's low word
    public static long negateLo(final long lo) {
        return -lo;
    }

    /// Whether `(hi, lo)` is below zero.
    ///
    /// @param hi the high word
    /// @return `true` if negative
    public static boolean isNegative(final long hi) {
        return hi < 0;
    }

    /// `(hi, lo) / divisor` rounded half up (away from zero on a tie), for a non-negative sum and
    /// a positive divisor, when the quotient fits a `long`.
    ///
    /// @param hi      the high word (0 or more)
    /// @param lo      the low word
    /// @param divisor the divisor (positive)
    /// @return the rounded quotient, or `Long.MAX_VALUE` if it does not fit
    public static long divideRoundHalfUp(final long hi, final long lo, final long divisor) {
        if (divisor <= 0 || hi < 0) {
            throw new IllegalArgumentException("divideRoundHalfUp needs a non-negative sum and a positive divisor");
        }
        if (Long.compareUnsigned(hi, divisor) >= 0) {
            return Long.MAX_VALUE;
        }
        long remainder = hi;
        long quotient = 0L;
        for (int bit = 63; bit >= 0; bit--) {
            boolean carry = remainder < 0;
            remainder = (remainder << 1) | ((lo >>> bit) & 1L);
            quotient <<= 1;
            if (carry || Long.compareUnsigned(remainder, divisor) >= 0) {
                remainder -= divisor;
                quotient |= 1L;
            }
        }
        // Round half up: compare twice the remainder with the divisor, unsigned.
        boolean roundUp = remainder < 0 || Long.compareUnsigned(remainder << 1, divisor) >= 0;
        if (quotient < 0 || (roundUp && quotient == Long.MAX_VALUE)) {
            return Long.MAX_VALUE;
        }
        return roundUp ? quotient + 1 : quotient;
    }
}
