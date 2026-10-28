package com.soliscode.market.api;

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
    void perUnit_isQuantityTimesPrice() {
        // 100 shares at $25.50 = $2,550.
        assertThat(Notional.of(100, 25_500_000_000L, PriceBasis.PER_UNIT, 1)).isEqualTo(2_550 * DOLLAR);
    }

    @Test
    void aTreasuryOrderOfOneMillionFaceAt99Point5_is995Thousand() {
        assertThat(Notional.of(1_000_000, 99_500_000_000L, PriceBasis.PERCENT_OF_PAR, 1)).isEqualTo(995_000 * DOLLAR);
        assertThat(NotionalBasis.of(PriceBasis.PERCENT_OF_PAR, null).notional(1_000_000, 99_500_000_000L))
                .isEqualTo(995_000 * DOLLAR);
    }

    @Test
    void theMultiplier_scalesTheNotional() {
        // 2 contracts of a 50× future at 4,000.25.
        assertThat(Notional.of(2, 4_000_250_000_000L, PriceBasis.PER_UNIT, 50)).isEqualTo(400_025 * DOLLAR);
    }

    @Test
    void oneBillionFaceAtPar_atAPriceScaleOf10To9_isExact_thoughQuantityTimesPriceDoesNotFitALong() {
        long price = 100L * 1_000_000_000L;              // 100.000000000 at 9 decimals
        long quantity = 1_000_000_000L;                  // $1bn face
        assertThat(Math.multiplyHigh(quantity, price)).as("q × p overflows 64 bits").isNotZero();
        assertThat(Notional.of(quantity, price, 9, PriceBasis.PERCENT_OF_PAR, 1))
                .isEqualTo(1_000_000_000L * DOLLAR);
    }

    @Test
    void aNotionalThatDoesNotFit_isTooLarge_neverWrapped() {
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
    void aNegativePrice_countsByItsMagnitude() {
        assertThat(Notional.of(10, -2_500_000_000L, PriceBasis.PER_UNIT, 1)).isEqualTo(25 * DOLLAR);
        assertThat(Notional.of(1, Long.MIN_VALUE, PriceBasis.PER_UNIT, 1)).isPositive();
    }

    @Test
    void nothingTraded_isZero() {
        assertThat(Notional.of(0, 99_500_000_000L, PriceBasis.PERCENT_OF_PAR, 1)).isZero();
        assertThat(Notional.of(100, 0, PriceBasis.PER_UNIT, 1)).isZero();
    }

    @Test
    void aFinerPriceScale_givesTheSameNotional_soALimitKeepsItsMeaning() {
        long atScale4 = Notional.of(1_000_000, 995_000, 4, PriceBasis.PERCENT_OF_PAR, 1);
        long atScale9 = Notional.of(1_000_000, 99_500_000_000L, 9, PriceBasis.PERCENT_OF_PAR, 1);
        assertThat(atScale9).isEqualTo(atScale4).isEqualTo(995_000 * DOLLAR);
    }

    @Test
    void sums_saturateInsteadOfWrapping() {
        assertThat(Notional.add(Long.MAX_VALUE - 1, 5)).isEqualTo(Long.MAX_VALUE);
        assertThat(Notional.add(Notional.TOO_LARGE, Notional.TOO_LARGE)).isEqualTo(Long.MAX_VALUE);
        assertThat(Notional.add(3, 4)).isEqualTo(7);
        assertThat(Notional.add(10, -4)).isEqualTo(6);
    }

    @Test
    void aMultiplierBelowOne_isRefused() {
        assertThatThrownBy(() -> new NotionalBasis(PriceBasis.PER_UNIT, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Notional.of(1, 1, PriceBasis.PER_UNIT, 0))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
