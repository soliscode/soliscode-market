/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0289: an order's notional, in currency × 10,000, on its instrument's price basis and
/// multiplier, exact when it fits and [Notional#TOO_LARGE] when it does not; never wrapped.
@Tag("unit")
class NotionalTest {

    private static final long DOLLAR = Notional.CURRENCY_SCALE;
    private static final long PX = PriceScale.UNIT;

    @Test
    @DisplayName("per unit is quantity times price")
    void perUnitIsQuantityTimesPrice() {
        // 100 shares at $25.50 = $2,550.
        assertThat(Notional.of(100, 25_500_000_000L, PriceBasis.PER_UNIT, 1)).isEqualTo(2_550 * DOLLAR);
    }

    @Test
    @DisplayName("a treasury order of one million face at 99 point 5 is 995 thousand")
    void aTreasuryOrderOfOneMillionFaceAt99Point5Is995Thousand() {
        assertThat(Notional.of(1_000_000, 99_500_000_000L, PriceBasis.PERCENT_OF_PAR, 1)).isEqualTo(995_000 * DOLLAR);
        assertThat(NotionalBasis.of(PriceBasis.PERCENT_OF_PAR, null).notional(1_000_000, 99_500_000_000L))
                .isEqualTo(995_000 * DOLLAR);
    }

    @Test
    @DisplayName("the multiplier scales the notional")
    void theMultiplierScalesTheNotional() {
        // 2 contracts of a 50× future at 4,000.25.
        assertThat(Notional.of(2, 4_000_250_000_000L, PriceBasis.PER_UNIT, 50)).isEqualTo(400_025 * DOLLAR);
    }

    @Test
    @DisplayName("one billion face at par at a price scale of 10 to 9 is exact though quantity times price does not "
            + "fit a long")
    void oneBillionFaceAtParAtAPriceScaleOf10To9IsExactThoughQuantityTimesPriceDoesNotFitALong() {
        long price = 100L * 1_000_000_000L;              // 100.000000000 at 9 decimals
        long quantity = 1_000_000_000L;                  // $1bn face
        assertThat(Math.multiplyHigh(quantity, price)).as("q × p overflows 64 bits").isNotZero();
        assertThat(Notional.of(quantity, price, 9, PriceBasis.PERCENT_OF_PAR, 1))
                .isEqualTo(1_000_000_000L * DOLLAR);
    }

    @Test
    @DisplayName("a notional that does not fit is too large never wrapped")
    void aNotionalThatDoesNotFitIsTooLargeNeverWrapped() {
        assertThat(Notional.of(Long.MAX_VALUE, Long.MAX_VALUE, PriceBasis.PER_UNIT, 1))
                .isEqualTo(Notional.TOO_LARGE);
        assertThat(Notional.of(1_000_000_000_000L, 1_000_000L * PX, PriceBasis.PER_UNIT, 1))
                .as("a trillion units at $1m").isEqualTo(Notional.TOO_LARGE);
        assertThat(Notional.of(1L << 40, 1L << 40, PriceBasis.PER_UNIT, Long.MAX_VALUE))
                .as("the multiplier pushes it past 128 bits").isEqualTo(Notional.TOO_LARGE);
        // At 10^9 and a trillion face, the notional itself is too large.
        assertThat(Notional.of(1_000_000_000_000_000L, 100L * 1_000_000_000L, 9, PriceBasis.PER_UNIT, 1))
                .isEqualTo(Notional.TOO_LARGE);
    }

    @Test
    @DisplayName("a negative price counts by its magnitude")
    void aNegativePriceCountsByItsMagnitude() {
        assertThat(Notional.of(10, -2_500_000_000L, PriceBasis.PER_UNIT, 1)).isEqualTo(25 * DOLLAR);
        assertThat(Notional.of(1, Long.MIN_VALUE, PriceBasis.PER_UNIT, 1)).isPositive();
    }

    @Test
    @DisplayName("nothing traded is zero")
    void nothingTradedIsZero() {
        assertThat(Notional.of(0, 99_500_000_000L, PriceBasis.PERCENT_OF_PAR, 1)).isZero();
        assertThat(Notional.of(100, 0, PriceBasis.PER_UNIT, 1)).isZero();
    }

    @Test
    @DisplayName("a finer price scale gives the same notional so a limit keeps its meaning")
    void aFinerPriceScaleGivesTheSameNotionalSoALimitKeepsItsMeaning() {
        long atScale4 = Notional.of(1_000_000, 995_000, 4, PriceBasis.PERCENT_OF_PAR, 1);
        long atScale9 = Notional.of(1_000_000, 99_500_000_000L, 9, PriceBasis.PERCENT_OF_PAR, 1);
        assertThat(atScale9).isEqualTo(atScale4).isEqualTo(995_000 * DOLLAR);
    }

    @Test
    @DisplayName("sums saturate instead of wrapping")
    void sumsSaturateInsteadOfWrapping() {
        assertThat(Notional.add(Long.MAX_VALUE - 1, 5)).isEqualTo(Long.MAX_VALUE);
        assertThat(Notional.add(Notional.TOO_LARGE, Notional.TOO_LARGE)).isEqualTo(Long.MAX_VALUE);
        assertThat(Notional.add(3, 4)).isEqualTo(7);
        assertThat(Notional.add(10, -4)).isEqualTo(6);
    }

    @Test
    @DisplayName("a price with fewer decimals than the currency is scaled up")
    void aPriceWithFewerDecimalsThanTheCurrencyIsScaledUp() {
        // 3 at 1.50 (2 decimals) = 4.50.
        assertThat(Notional.of(3, 150, 2, PriceBasis.PER_UNIT, 1)).isEqualTo(45_000L);
        // 1,000 face at 99 (0 decimals) percent of par = 990.
        assertThat(Notional.of(1_000, 99, 0, PriceBasis.PERCENT_OF_PAR, 1)).isEqualTo(990 * DOLLAR);
        // At the currency's own 4 decimals nothing is divided: 2 at 1.2345 = 2.4690.
        assertThat(Notional.of(2, 12_345, 4, PriceBasis.PER_UNIT, 1)).isEqualTo(24_690L);
    }

    @Test
    @DisplayName("scaling up a product that does not fit is too large")
    void scalingUpAProductThatDoesNotFitIsTooLarge() {
        assertThat(Notional.of(Long.MAX_VALUE, Long.MAX_VALUE, 0, PriceBasis.PER_UNIT, 1))
                .as("the product itself is over 64 bits").isEqualTo(Notional.TOO_LARGE);
        assertThat(Notional.of(2, 1L << 62, 0, PriceBasis.PER_UNIT, 1))
                .as("the product is over 63 bits").isEqualTo(Notional.TOO_LARGE);
        assertThat(Notional.of(1, 1L << 62, 0, PriceBasis.PER_UNIT, 1))
                .as("x 10,000 is over 64 bits").isEqualTo(Notional.TOO_LARGE);
        assertThat(Notional.of(1, 1L << 60, 3, PriceBasis.PER_UNIT, 1))
                .as("x 10 is over 63 bits").isEqualTo(Notional.TOO_LARGE);
    }

    @Test
    @DisplayName("a basis takes its defaults for absent parts")
    void aBasisTakesItsDefaultsForAbsentParts() {
        assertThat(NotionalBasis.of(null, null)).isEqualTo(new NotionalBasis(PriceBasis.PER_UNIT, 1L));
        assertThat(NotionalBasis.of(null, 100L)).isEqualTo(new NotionalBasis(PriceBasis.PER_UNIT, 100L));
        assertThat(NotionalBasis.of(PriceBasis.PERCENT_OF_PAR, null))
                .isEqualTo(new NotionalBasis(PriceBasis.PERCENT_OF_PAR, 1L));
        assertThat(NotionalBasis.of(PriceBasis.PERCENT_OF_PAR, 10L))
                .isEqualTo(new NotionalBasis(PriceBasis.PERCENT_OF_PAR, 10L));
    }

    @Test
    @DisplayName("a multiplier below one is refused")
    void aMultiplierBelowOneIsRefused() {
        assertThatThrownBy(() -> new NotionalBasis(PriceBasis.PER_UNIT, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Notional.of(1, 1, PriceBasis.PER_UNIT, 0))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
