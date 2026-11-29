/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.math.BigDecimal;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0290 (ADR 046): the venue's one price scale of 10⁹, and the decimal form of a price.
@Tag("unit")
class PriceScaleTest {

    @Test
    @DisplayName("every binary tick to 1 over 512 is exact")
    void everyBinaryTickTo1Over512IsExact() {
        for (int denominator = 2; denominator <= 512; denominator *= 2) {
            assertThat(PriceScale.UNIT % denominator).as("1/" + denominator).isZero();
        }
        assertThat(PriceScale.parse("0.00390625")).isEqualTo(3_906_250L);
        assertThat(PriceScale.parse("99.515625")).isEqualTo(99_515_625_000L);
        assertThat(PriceScale.parse("99.50390625")).isEqualTo(99_503_906_250L);
    }

    @Test
    @DisplayName("format writes the decimal without trailing zeros")
    void formatWritesTheDecimalWithoutTrailingZeros() {
        assertThat(PriceScale.format(99_515_625_000L)).isEqualTo("99.515625");
        assertThat(PriceScale.format(100L * PriceScale.UNIT)).isEqualTo("100");
        assertThat(PriceScale.format(-500_000_000L)).isEqualTo("-0.5");
        assertThat(PriceScale.format(1L)).isEqualTo("0.000000001");
        assertThat(PriceScale.format(0L)).isEqualTo("0");
    }

    @Test
    @DisplayName("append to matches format")
    void appendToMatchesFormat() {
        long[] prices = {0L, 1L, -1L, 3_906_250L, 99_503_906_250L, -500_000_000L, 100L * PriceScale.UNIT,
            Long.MAX_VALUE, Long.MIN_VALUE + 1};
        for (final long price : prices) {
            assertThat(PriceScale.appendTo(new StringBuilder(), price).toString())
                    .as(Long.toString(price)).isEqualTo(PriceScale.format(price));
        }
    }

    @Test
    @DisplayName("mantissa and exponent are the shortest exact form")
    void mantissaAndExponentAreTheShortestExactForm() {
        assertThat(PriceScale.mantissa(99_515_625_000L)).isEqualTo(99_515_625L);
        assertThat(PriceScale.exponent(99_515_625_000L)).isEqualTo(6);
        assertThat(PriceScale.mantissa(100L * PriceScale.UNIT)).isEqualTo(100L);
        assertThat(PriceScale.exponent(100L * PriceScale.UNIT)).isZero();
        assertThat(PriceScale.mantissa(0L)).isZero();
        assertThat(PriceScale.exponent(1L)).isEqualTo(9);
    }

    @Test
    @DisplayName("parse round trips format")
    void parseRoundTripsFormat() {
        String[] decimals = {"0", "1", "0.000000001", "99.515625", "-0.5", "1500", "0.0078125", "0.015625"};
        for (final String decimal : decimals) {
            assertThat(PriceScale.format(PriceScale.parse(decimal))).isEqualTo(decimal);
        }
        assertThat(PriceScale.parse(" 99.5000 ")).isEqualTo(99_500_000_000L);
        assertThat(PriceScale.parseNullable(null)).isNull();
        assertThat(PriceScale.parseNullable(" ")).isNull();
    }

    @Test
    @DisplayName("parse refuses what it cannot hold")
    void parseRefusesWhatItCannotHold() {
        assertThatThrownBy(() -> PriceScale.parse("0.0000000001")).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("more than 9 decimals");
        assertThatThrownBy(() -> PriceScale.parse("99999999999")).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("too large");
        assertThatThrownBy(() -> PriceScale.parse("ten")).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not a decimal");
    }

    @Test
    @DisplayName("to big decimal is exact")
    void toBigDecimalIsExact() {
        assertThat(PriceScale.toBigDecimal(99_503_906_250L)).isEqualByComparingTo(new BigDecimal("99.50390625"));
    }
}
