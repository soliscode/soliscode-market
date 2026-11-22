/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.fixmd.spi.MdRejectReason;
import com.soliscode.market.marketdata.fixmd.reject.MdRejectReasonValues;

import static org.assertj.core.api.Assertions.assertThat;

final class MdRejectReasonValuesTest {

    @Test
    void translatesEveryEnumValue() {
        for (final MdRejectReason r : MdRejectReason.values()) {
            final char value = MdRejectReasonValues.toFix44(r);
            // T-0217: a FIX 4.4 value, or none. Never "99", never a value that means
            // something else.
            assertThat(value == MdRejectReasonValues.FIX44_NONE || MdRejectReasonValues.isFix44Value(value))
                    .as("281 for %s", r).isTrue();
            assertThat(MdRejectReasonValues.textTokenBytes(r)).isNotEmpty();
        }
    }

    @Test
    void eachReasonMapsToTheClosestFix44Value() {
        assertThat(MdRejectReasonValues.toFix44(MdRejectReason.UNKNOWN_SYMBOL)).isEqualTo('0');
        assertThat(MdRejectReasonValues.toFix44(MdRejectReason.UNAUTHORIZED))
                .as("an entitlement failure is masked as an unknown symbol").isEqualTo('0');
        assertThat(MdRejectReasonValues.toFix44(MdRejectReason.DUPLICATE_MDREQID)).isEqualTo('1');
        assertThat(MdRejectReasonValues.toFix44(MdRejectReason.SUBSCRIPTION_LIMIT_EXCEEDED)).isEqualTo('2');
        assertThat(MdRejectReasonValues.toFix44(MdRejectReason.FEATURE_NOT_ENABLED))
                .as("no FIX 4.4 value fits: 281 is left out").isEqualTo(MdRejectReasonValues.FIX44_NONE);
    }

    @Test
    @DisplayName("is fix 44 value accepts the thirteen defined values only")
    void isFix44ValueAcceptsTheThirteenDefinedValuesOnly() {
        for (final char c : "0123456789ABC".toCharArray()) {
            assertThat(MdRejectReasonValues.isFix44Value(c)).as("value %s", c).isTrue();
        }
        assertThat(MdRejectReasonValues.isFix44Value('D')).isFalse();
        assertThat(MdRejectReasonValues.isFix44Value('a')).isFalse();
        assertThat(MdRejectReasonValues.isFix44Value(MdRejectReasonValues.FIX44_NONE)).isFalse();
    }

    @Test
    void textTokenBytesReturnsFreshCopy() {
        final byte[] a = MdRejectReasonValues.textTokenBytes(MdRejectReason.UNAUTHORIZED);
        final byte[] b = MdRejectReasonValues.textTokenBytes(MdRejectReason.UNAUTHORIZED);
        assertThat(a).isNotSameAs(b);
        assertThat(a).containsExactly(b);
    }
}
