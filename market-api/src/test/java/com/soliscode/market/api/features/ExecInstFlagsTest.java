/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.features;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class ExecInstFlagsTest {

    @Test
    @DisplayName("parse null or empty is none mask")
    void parseNullOrEmptyIsNoneMask() {
        assertThat(ExecInstFlags.parse(null)).isEqualTo(ExecInstFlags.NONE);
        assertThat(ExecInstFlags.parse("")).isEqualTo(ExecInstFlags.NONE);
        assertThat(ExecInstFlags.parse("   ")).isEqualTo(ExecInstFlags.NONE);
    }

    @Test
    @DisplayName("parse single flag matches bit constant")
    void parseSingleFlagMatchesBitConstant() {
        assertThat(ExecInstFlags.parse("G")).isEqualTo(ExecInstFlags.AON);
        assertThat(ExecInstFlags.parse("6")).isEqualTo(ExecInstFlags.PDI);
        assertThat(ExecInstFlags.parse("E")).isEqualTo(ExecInstFlags.DNI);
        assertThat(ExecInstFlags.parse("F")).isEqualTo(ExecInstFlags.DNR);
        assertThat(ExecInstFlags.parse("S")).isEqualTo(ExecInstFlags.SUSPEND);
        assertThat(ExecInstFlags.parse("d")).isEqualTo(ExecInstFlags.CINB);
    }

    @Test
    @DisplayName("parse multiple flags ors bits together")
    void parseMultipleFlagsOrsBitsTogether() {
        Integer mask = ExecInstFlags.parse("G E F");
        assertThat(mask).isEqualTo(
                ExecInstFlags.AON | ExecInstFlags.DNI | ExecInstFlags.DNR);
    }

    @Test
    @DisplayName("parse unrecognised flag returns null")
    void parseUnrecognisedFlagReturnsNull() {
        assertThat(ExecInstFlags.parse("Z")).isNull();
        assertThat(ExecInstFlags.parse("G Z")).isNull();
        // multi-character token is rejected
        assertThat(ExecInstFlags.parse("GG")).isNull();
    }

    @Test
    @DisplayName("has returns correct bit")
    void hasReturnsCorrectBit() {
        int mask = ExecInstFlags.AON | ExecInstFlags.PDI;
        assertThat(ExecInstFlags.has(mask, ExecInstFeature.AON)).isTrue();
        assertThat(ExecInstFlags.has(mask, ExecInstFeature.PDI)).isTrue();
        assertThat(ExecInstFlags.has(mask, ExecInstFeature.DNI)).isFalse();
        assertThat(ExecInstFlags.has(mask, ExecInstFeature.SUSPEND)).isFalse();
    }

    @Test
    @DisplayName("bit returns single bit for each feature")
    void bitReturnsSingleBitForEachFeature() {
        assertThat(ExecInstFlags.bit(ExecInstFeature.AON)).isEqualTo(ExecInstFlags.AON);
        assertThat(ExecInstFlags.bit(ExecInstFeature.PDI)).isEqualTo(ExecInstFlags.PDI);
        assertThat(ExecInstFlags.bit(ExecInstFeature.DNI)).isEqualTo(ExecInstFlags.DNI);
        assertThat(ExecInstFlags.bit(ExecInstFeature.DNR)).isEqualTo(ExecInstFlags.DNR);
        assertThat(ExecInstFlags.bit(ExecInstFeature.SUSPEND)).isEqualTo(ExecInstFlags.SUSPEND);
        assertThat(ExecInstFlags.bit(ExecInstFeature.CINB)).isEqualTo(ExecInstFlags.CINB);
    }

    @Test
    @DisplayName("to fix string round trips parse")
    void toFixStringRoundTripsParse() {
        assertThat(ExecInstFlags.toFixString(ExecInstFlags.NONE)).isEmpty();
        assertThat(ExecInstFlags.toFixString(ExecInstFlags.AON)).isEqualTo("G");
        assertThat(ExecInstFlags.toFixString(
                ExecInstFlags.AON | ExecInstFlags.DNI | ExecInstFlags.DNR))
                .isEqualTo("G E F");
        // Round-trip through parse
        int original = ExecInstFlags.PDI | ExecInstFlags.SUSPEND | ExecInstFlags.CINB;
        assertThat(ExecInstFlags.parse(ExecInstFlags.toFixString(original)))
                .isEqualTo(original);
    }

    @Test
    void parseReadsAnyCharSequenceInPlace() {
        for (final String raw : new String[] {"", " ", "G", "6 E F", " G", "G6", "Z", "E E"}) {
            CharSequence unprintable = new CharSequence() {
                @Override
                public int length() {
                    return raw.length();
                }

                @Override
                public char charAt(final int index) {
                    return raw.charAt(index);
                }

                @Override
                public CharSequence subSequence(final int start, final int end) {
                    throw new AssertionError("parse copies the field");
                }

                @Override
                public String toString() {
                    throw new AssertionError("parse makes a String, on the order-entry path");
                }
            };
            assertThat(ExecInstFlags.parse(unprintable) == null).as(raw).isEqualTo(ExecInstFlags.parse(raw) == null);
            if (ExecInstFlags.parse(raw) != null) {
                assertThat(ExecInstFlags.parse(unprintable)).as(raw).isEqualTo(ExecInstFlags.parse(raw));
            }
        }
    }
}
