/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixoe.spi;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0288: a decoded decimal converts into the venue's units exactly, or is reported; it is never
/// truncated or rounded.
@Tag("unit")
class OeDecimalsTest {

    private static final int PRICE = OeDecimals.PRICE_DECIMALS;

    @Test
    @DisplayName("a price with the venues decimals or fewer is exact")
    void aPriceWithTheVenuesDecimalsOrFewerIsExact() {
        assertThat(OeDecimals.toFixedPoint(995156, 4, PRICE)).isEqualTo(99_515_600_000L);
        assertThat(OeDecimals.toFixedPoint(9951, 2, PRICE)).isEqualTo(99_510_000_000L);
        assertThat(OeDecimals.toFixedPoint(100, 0, PRICE)).isEqualTo(100_000_000_000L);
        assertThat(OeDecimals.toFixedPoint(-25, 1, PRICE)).isEqualTo(-2_500_000_000L);
        assertThat(OeDecimals.toFixedPoint(99515625, 6, PRICE)).as("99.515625").isEqualTo(99_515_625_000L);
        assertThat(OeDecimals.toFixedPoint(390625, 8, PRICE)).as("1/256").isEqualTo(3_906_250L);
        assertThat(OeDecimals.toFixedPoint(1953125, 9, PRICE)).as("1/512").isEqualTo(1_953_125L);
    }

    @Test
    @DisplayName("trailing zeros past the venues decimals are exact")
    void trailingZerosPastTheVenuesDecimalsAreExact() {
        assertThat(OeDecimals.toFixedPoint(9950000, 5, PRICE)).as("99.50000").isEqualTo(99_500_000_000L);
        assertThat(OeDecimals.toFixedPoint(1_000_000_000_000L, 12, PRICE)).as("1.000000000000")
                .isEqualTo(1_000_000_000L);
    }

    @Test
    @DisplayName("more places than the venue holds is inexact never truncated")
    void morePlacesThanTheVenueHoldsIsInexactNeverTruncated() {
        assertThat(OeDecimals.toFixedPoint(9951562501L, 10, PRICE)).as("0.9951562501")
                .isEqualTo(OeDecimals.INEXACT);
        assertThat(OeDecimals.toFixedPoint(-1, 10, PRICE)).as("-0.0000000001, which truncated to 0")
                .isEqualTo(OeDecimals.INEXACT);
        assertThat(OeDecimals.toFixedPoint(1, 30, PRICE)).isEqualTo(OeDecimals.INEXACT);
        assertThat(OeDecimals.toFixedPoint(0, 30, PRICE)).isZero();
    }

    @Test
    @DisplayName("a value too large once scaled is too large not wrapped")
    void aValueTooLargeOnceScaledIsTooLargeNotWrapped() {
        assertThat(OeDecimals.toFixedPoint(Long.MAX_VALUE / 10, 0, PRICE)).isEqualTo(OeDecimals.TOO_LARGE);
        assertThat(OeDecimals.toFixedPoint(Long.MIN_VALUE / 10, 0, PRICE)).isEqualTo(OeDecimals.TOO_LARGE);
        assertThat(OeDecimals.toFixedPoint(5, 0, 25)).as("an exponent pow10 cannot hold")
                .isEqualTo(OeDecimals.TOO_LARGE);
        assertThat(OeDecimals.toFixedPoint(Long.MIN_VALUE, 0, 0)).isEqualTo(OeDecimals.TOO_LARGE);
    }

    @Test
    @DisplayName("a whole quantity is exact and a fractional one is not")
    void aWholeQuantityIsExactAndAFractionalOneIsNot() {
        assertThat(OeDecimals.toFixedPoint(100, 0, 0)).isEqualTo(100L);
        assertThat(OeDecimals.toFixedPoint(1000, 1, 0)).as("100.0").isEqualTo(100L);
        assertThat(OeDecimals.toFixedPoint(1005, 1, 0)).as("100.5, which truncated to 100")
                .isEqualTo(OeDecimals.INEXACT);
    }

    @Test
    void onlyValuesAreValues() {
        assertThat(OeDecimals.isValue(0L)).isTrue();
        assertThat(OeDecimals.isValue(-1L)).isTrue();
        assertThat(OeDecimals.isValue(OeDecimals.INEXACT)).isFalse();
        assertThat(OeDecimals.isValue(OeDecimals.TOO_LARGE)).isFalse();
    }

    @Test
    @DisplayName("the reject texts name the field and the value as sent")
    void theRejectTextsNameTheFieldAndTheValueAsSent() {
        assertThat(OeDecimals.tooManyDecimals("Price", "99.5156250001"))
                .isEqualTo("Price 99.5156250001 has more decimals than the venue's 9");
        assertThat(OeDecimals.tooLarge("OrderQty", "99999999999999999999"))
                .isEqualTo("OrderQty 99999999999999999999 is too large for the venue to hold");
        assertThat(OeDecimals.notWhole("MinQty", "10.5")).isEqualTo("MinQty 10.5 is not a whole number");
    }
}
