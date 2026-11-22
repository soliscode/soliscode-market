/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixoe.plugins.fix44standard;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.fixoe.spi.OeDecimals;

import uk.co.real_logic.artio.util.MutableAsciiBuffer;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0288: the FIX 4.4 order decoder reads each price and quantity exactly, and keeps the first
/// one it cannot hold for the reject; it never truncates or rounds.
@Tag("unit")
class Fix44OeDecodersExactTest {

    private final Fix44OeDecoders.OrderDecoder decoder = new Fix44OeDecoders.OrderDecoder();

    @BeforeEach
    void reset() {
        decoder.reset();
    }

    private void field(final int tag, final String value) {
        byte[] bytes = value.getBytes(StandardCharsets.US_ASCII);
        decoder.onField(tag, new MutableAsciiBuffer(bytes), 0, bytes.length);
    }

    @Test
    @DisplayName("exact values are read and nothing is reported")
    void exactValuesAreReadAndNothingIsReported() {
        field(44, "99.515625");
        field(99, "99.50000");
        field(38, "100");
        field(110, "10.0");
        field(111, "50");
        field(211, "-2");
        field(1096, "101");

        assertThat(decoder.price()).isEqualTo(99_515_625_000L);
        assertThat(decoder.stopPx()).isEqualTo(99_500_000_000L);
        assertThat(decoder.orderQty()).isEqualTo(100L);
        assertThat(decoder.minQty()).isEqualTo(10L);
        assertThat(decoder.displayQty()).isEqualTo(50L);
        assertThat(decoder.pegOffset()).isEqualTo(-2);
        assertThat(decoder.pegLimitPrice()).isEqualTo(101_000_000_000L);
        assertThat(decoder.inexactValue()).isNull();
    }

    @Test
    @DisplayName("a price with more decimals is reported never truncated")
    void aPriceWithMoreDecimalsIsReportedNeverTruncated() {
        field(44, "99.5156250001");
        assertThat(decoder.inexactValue())
                .isEqualTo("Price 99.5156250001 has more decimals than the venue's 9");
        assertThat(decoder.inexactValueTooLarge()).isFalse();
    }

    @Test
    @DisplayName("each price field is named in the report")
    void eachPriceFieldIsNamedInTheReport() {
        field(99, "1.0000000001");
        assertThat(decoder.inexactValue()).startsWith("StopPx 1.0000000001 ");
        decoder.reset();
        field(1096, "-0.0000000001");
        assertThat(decoder.inexactValue()).startsWith("PegPriceLimit -0.0000000001 ");
    }

    @Test
    @DisplayName("a fractional quantity is reported never truncated")
    void aFractionalQuantityIsReportedNeverTruncated() {
        field(38, "100.5");
        assertThat(decoder.inexactValue()).isEqualTo("OrderQty 100.5 is not a whole number");
        decoder.reset();
        field(110, "10.25");
        assertThat(decoder.inexactValue()).isEqualTo("MinQty 10.25 is not a whole number");
        decoder.reset();
        field(111, "0.5");
        assertThat(decoder.inexactValue()).isEqualTo("MaxFloor 0.5 is not a whole number");
    }

    @Test
    @DisplayName("a peg offset that is not whole ticks is reported never rounded")
    void aPegOffsetThatIsNotWholeTicksIsReportedNeverRounded() {
        field(211, "1.5");
        assertThat(decoder.inexactValue()).isEqualTo(OeDecimals.PEG_OFFSET_NOT_WHOLE_TICKS);
        assertThat(decoder.pegOffset()).isZero();
    }

    @Test
    @DisplayName("a value too large to hold is reported as too large")
    void aValueTooLargeToHoldIsReportedAsTooLarge() {
        field(44, "922337203685477580");
        assertThat(decoder.inexactValue()).isEqualTo("Price 922337203685477580 is too large for the venue to hold");
        assertThat(decoder.inexactValueTooLarge()).isTrue();
        decoder.reset();
        field(38, "123456789012345678901234567890");
        assertThat(decoder.inexactValue()).startsWith("OrderQty 123456789012345678901234567890 is too large");
        assertThat(decoder.inexactValueTooLarge()).isTrue();
        decoder.reset();
        field(211, "3000000000");
        assertThat(decoder.inexactValue()).startsWith("PegOffsetValue 3000000000 is too large");
    }

    @Test
    @DisplayName("the first problem is the one reported and a reset clears it")
    void theFirstProblemIsTheOneReportedAndAResetClearsIt() {
        field(38, "1.5");
        field(44, "1.123456");
        assertThat(decoder.inexactValue()).startsWith("OrderQty ");
        decoder.reset();
        assertThat(decoder.inexactValue()).isNull();
        assertThat(decoder.inexactValueTooLarge()).isFalse();
    }
}
