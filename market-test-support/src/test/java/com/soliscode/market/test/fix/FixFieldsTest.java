/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.fix;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class FixFieldsTest {

    @Test
    void everyFieldIsGivenInWireOrderRepeatsIncluded() {
        List<String> fields = fields("35=W\u0001268=2\u0001269=0\u0001270=10\u0001269=1\u0001270=11\u0001");

        assertThat(fields).containsExactly("35=W", "268=2", "269=0", "270=10", "269=1", "270=11");
    }

    @Test
    void aTagThatIsNotANumberIsMinusOne() {
        assertThat(fields("3x=1\u000155=AAPL\u0001")).containsExactly("-1=1", "55=AAPL");
    }

    @Test
    void anEmptyValueIsAFieldOfLengthZero() {
        assertThat(fields("58=\u000155=AAPL\u0001")).containsExactly("58=", "55=AAPL");
    }

    @Test
    void theWalkStopsAtAFieldWithoutAnEqualsSign() {
        assertThat(fields("55=AAPL\u0001garbage\u000154=1\u0001")).containsExactly("55=AAPL");
        assertThat(fields("55=AAPL\u0001garbage")).containsExactly("55=AAPL");
    }

    @Test
    void theWalkStopsAtAValueWithoutItsSoh() {
        assertThat(fields("55=AAPL\u000154=1")).containsExactly("55=AAPL");
    }

    @Test
    void tagNumberReadsTheDigits() {
        byte[] bytes = "1234=".getBytes(StandardCharsets.US_ASCII);
        assertThat(FixFields.tagNumber(bytes, 0, 4)).isEqualTo(1234);
        assertThat(FixFields.tagNumber(bytes, 0, 0)).isZero();
        assertThat(FixFields.tagNumber(bytes, 0, 5)).isEqualTo(-1);
    }

    private static List<String> fields(final String message) {
        List<String> fields = new ArrayList<>();
        FixFields.forEach(message.getBytes(StandardCharsets.US_ASCII),
                (tag, bytes, offset, length) -> fields.add(tag + "=" + FixFields.ascii(bytes, offset, length)));
        return fields;
    }
}
