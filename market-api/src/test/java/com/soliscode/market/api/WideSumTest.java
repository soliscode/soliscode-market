/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.SplittableRandom;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0290: a 128-bit cumulative notional and the AvgPx taken from it, checked against `BigInteger`.
@Tag("unit")
class WideSumTest {

    private static final BigInteger TWO_64 = BigInteger.ONE.shiftLeft(64);

    private static BigInteger value(final long hi, final long lo) {
        return BigInteger.valueOf(hi).shiftLeft(64).add(new BigInteger(Long.toUnsignedString(lo)));
    }

    @Test
    @DisplayName("a billion face at par at nine decimals is held exactly")
    void aBillionFaceAtParAtNineDecimalsIsHeldExactly() {
        long quantity = 1_000_000_000L;
        long price = 100L * PriceScale.UNIT;
        long hi = WideSum.productHi(quantity, price);
        long lo = WideSum.productLo(quantity, price);
        assertThat(hi).as("the product outgrows a long").isNotZero();
        assertThat(value(hi, lo)).isEqualTo(BigInteger.valueOf(quantity).multiply(BigInteger.valueOf(price)));
        assertThat(WideSum.divideRoundHalfUp(hi, lo, quantity)).isEqualTo(price);
    }

    @Test
    @DisplayName("sums and negations match big integer")
    void sumsAndNegationsMatchBigInteger() {
        SplittableRandom random = new SplittableRandom(290);
        for (int i = 0; i < 10_000; i++) {
            long aHi = random.nextLong(-1L << 40, 1L << 40);
            long aLo = random.nextLong();
            long bHi = random.nextLong(-1L << 40, 1L << 40);
            long bLo = random.nextLong();
            BigInteger sum = value(aHi, aLo).add(value(bHi, bLo));
            assertThat(value(WideSum.addHi(aHi, aLo, bHi, bLo), WideSum.addLo(aLo, bLo))).isEqualTo(sum);
            assertThat(value(WideSum.negateHi(aHi, aLo), WideSum.negateLo(aLo))).isEqualTo(value(aHi, aLo).negate());
            assertThat(WideSum.isNegative(aHi)).isEqualTo(value(aHi, aLo).signum() < 0);
        }
    }

    @Test
    @DisplayName("division rounds half up like big decimal")
    void divisionRoundsHalfUpLikeBigDecimal() {
        SplittableRandom random = new SplittableRandom(46);
        for (int i = 0; i < 10_000; i++) {
            long divisor = random.nextLong(1, Long.MAX_VALUE);
            long hi = random.nextLong(0, Math.min(divisor, 1L << 50));
            long lo = random.nextLong();
            BigInteger expected = new BigDecimal(value(hi, lo))
                    .divide(new BigDecimal(divisor), 0, RoundingMode.HALF_UP).toBigInteger();
            long got = WideSum.divideRoundHalfUp(hi, lo, divisor);
            if (expected.bitLength() < 64) {
                assertThat(got).isEqualTo(expected.longValueExact());
            } else {
                assertThat(got).isEqualTo(Long.MAX_VALUE);
            }
        }
    }

    @Test
    @DisplayName("a tie rounds up")
    void aTieRoundsUp() {
        // 3 fills summing to 1 unit + 1/2: 3 / 2 = 1.5 rounds to 2; 5 / 2 = 2.5 rounds to 3.
        assertThat(WideSum.divideRoundHalfUp(0, 3, 2)).isEqualTo(2);
        assertThat(WideSum.divideRoundHalfUp(0, 5, 2)).isEqualTo(3);
        assertThat(WideSum.divideRoundHalfUp(0, 4, 3)).isEqualTo(1);
        assertThat(WideSum.divideRoundHalfUp(0, -1L, 1)).as("2^64 - 1 does not fit").isEqualTo(Long.MAX_VALUE);
    }

    @Test
    @DisplayName("a quotient that does not fit is the largest long")
    void aQuotientThatDoesNotFitIsTheLargestLong() {
        assertThat(WideSum.divideRoundHalfUp(5, 0, 5)).isEqualTo(Long.MAX_VALUE);
        assertThat(value(1, 0)).isEqualTo(TWO_64);
    }

    @Test
    @DisplayName("a quotient at the largest long fits, and rounding it up does not")
    void aQuotientAtTheLargestLongFitsAndRoundingItUpDoesNot() {
        // (2^64 - 4) / 2 = 2^63 - 2, exact.
        assertThat(WideSum.divideRoundHalfUp(0, -4L, 2)).isEqualTo(Long.MAX_VALUE - 1);
        // (2^64 - 2) / 2 = 2^63 - 1, exact: the largest long itself.
        assertThat(WideSum.divideRoundHalfUp(0, -2L, 2)).isEqualTo(Long.MAX_VALUE);
        // (2^64 - 1) / 2 = 2^63 - 0.5, which rounds up to 2^63 and does not fit.
        assertThat(WideSum.divideRoundHalfUp(0, -1L, 2)).isEqualTo(Long.MAX_VALUE);
        // (2^64 - 3) / 2 = 2^63 - 1.5, which rounds up to 2^63 - 1.
        assertThat(WideSum.divideRoundHalfUp(0, -3L, 2)).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    @DisplayName("a negative sum or divisor is refused")
    void aNegativeSumOrDivisorIsRefused() {
        assertThatThrownBy(() -> WideSum.divideRoundHalfUp(-1, 0, 5)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> WideSum.divideRoundHalfUp(0, 5, 0)).isInstanceOf(IllegalArgumentException.class);
    }
}
