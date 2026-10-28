package com.soliscode.market.api.fixoe.spi;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0288: a decoded decimal converts into the venue's units exactly, or is reported; it is never
/// truncated or rounded.
@Tag("unit")
class OeDecimalsTest {

    private static final int PRICE = OeDecimals.PRICE_DECIMALS;

    @Test
    void aPriceWithTheVenuesDecimalsOrFewer_isExact() {
        assertThat(OeDecimals.toFixedPoint(995156, 4, PRICE)).isEqualTo(995156L);
        assertThat(OeDecimals.toFixedPoint(9951, 2, PRICE)).isEqualTo(995100L);
        assertThat(OeDecimals.toFixedPoint(100, 0, PRICE)).isEqualTo(1_000_000L);
        assertThat(OeDecimals.toFixedPoint(-25, 1, PRICE)).isEqualTo(-25_000L);
    }

    @Test
    void trailingZerosPastTheVenuesDecimals_areExact() {
        assertThat(OeDecimals.toFixedPoint(9950000, 5, PRICE)).as("99.50000").isEqualTo(995000L);
        assertThat(OeDecimals.toFixedPoint(100_000_000, 8, PRICE)).as("1.00000000").isEqualTo(10_000L);
    }

    @Test
    void morePlacesThanTheVenueHolds_isInexact_neverTruncated() {
        assertThat(OeDecimals.toFixedPoint(99515625, 6, PRICE)).as("99.515625").isEqualTo(OeDecimals.INEXACT);
        assertThat(OeDecimals.toFixedPoint(100010001, 6, PRICE)).as("100.010001").isEqualTo(OeDecimals.INEXACT);
        assertThat(OeDecimals.toFixedPoint(-1, 5, PRICE)).as("-0.00001, which truncated to 0")
                .isEqualTo(OeDecimals.INEXACT);
        assertThat(OeDecimals.toFixedPoint(1, 30, PRICE)).isEqualTo(OeDecimals.INEXACT);
        assertThat(OeDecimals.toFixedPoint(0, 30, PRICE)).isZero();
    }

    @Test
    void aValueTooLargeOnceScaled_isTooLarge_notWrapped() {
        assertThat(OeDecimals.toFixedPoint(Long.MAX_VALUE / 10, 0, PRICE)).isEqualTo(OeDecimals.TOO_LARGE);
        assertThat(OeDecimals.toFixedPoint(Long.MIN_VALUE / 10, 0, PRICE)).isEqualTo(OeDecimals.TOO_LARGE);
        assertThat(OeDecimals.toFixedPoint(5, 0, 25)).as("an exponent pow10 cannot hold")
                .isEqualTo(OeDecimals.TOO_LARGE);
        assertThat(OeDecimals.toFixedPoint(Long.MIN_VALUE, 0, 0)).isEqualTo(OeDecimals.TOO_LARGE);
    }

    @Test
    void aWholeQuantity_isExact_andAFractionalOneIsNot() {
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
    void theRejectTexts_nameTheFieldAndTheValueAsSent() {
        assertThat(OeDecimals.tooManyDecimals("Price", "99.515625"))
                .isEqualTo("Price 99.515625 has more decimals than the venue's 4");
        assertThat(OeDecimals.tooLarge("OrderQty", "99999999999999999999"))
                .isEqualTo("OrderQty 99999999999999999999 is too large for the venue to hold");
        assertThat(OeDecimals.notWhole("MinQty", "10.5")).isEqualTo("MinQty 10.5 is not a whole number");
    }
}
