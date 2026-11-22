/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class PegTypeTest {

    // --- wireValue() ---

    @Test
    @DisplayName("should have correct wire value for none")
    void shouldHaveCorrectWireValueForNone() {
        assertThat(PegType.NONE.wireValue()).isEqualTo((byte) 0);
    }

    @Test
    @DisplayName("should have correct wire value for bid peg")
    void shouldHaveCorrectWireValueForBidPeg() {
        assertThat(PegType.BID_PEG.wireValue()).isEqualTo((byte) 1);
    }

    @Test
    @DisplayName("should have correct wire value for ask peg")
    void shouldHaveCorrectWireValueForAskPeg() {
        assertThat(PegType.ASK_PEG.wireValue()).isEqualTo((byte) 2);
    }

    @Test
    @DisplayName("should have correct wire value for mid peg")
    void shouldHaveCorrectWireValueForMidPeg() {
        assertThat(PegType.MID_PEG.wireValue()).isEqualTo((byte) 3);
    }

    @Test
    @DisplayName("should have correct wire value for market peg")
    void shouldHaveCorrectWireValueForMarketPeg() {
        assertThat(PegType.MARKET_PEG.wireValue()).isEqualTo((byte) 4);
    }

    @Test
    @DisplayName("should have correct wire value for last peg")
    void shouldHaveCorrectWireValueForLastPeg() {
        // T-0065 added LAST_PEG at wire 5.
        assertThat(PegType.LAST_PEG.wireValue()).isEqualTo((byte) 5);
    }

    @Test
    @DisplayName("should have no duplicate wire values")
    void shouldHaveNoDuplicateWireValues() {
        Set<Byte> wireValues = Arrays.stream(PegType.values())
                .map(PegType::wireValue)
                .collect(Collectors.toSet());
        assertThat(wireValues).hasSize(PegType.values().length);
    }

    // --- fromWire() round-trips ---

    @Test
    @DisplayName("should round trip for none")
    void shouldRoundTripForNone() {
        assertThat(PegType.fromWire(PegType.NONE.wireValue())).isEqualTo(PegType.NONE);
    }

    @Test
    @DisplayName("should round trip for bid peg")
    void shouldRoundTripForBidPeg() {
        assertThat(PegType.fromWire(PegType.BID_PEG.wireValue())).isEqualTo(PegType.BID_PEG);
    }

    @Test
    @DisplayName("should round trip for ask peg")
    void shouldRoundTripForAskPeg() {
        assertThat(PegType.fromWire(PegType.ASK_PEG.wireValue())).isEqualTo(PegType.ASK_PEG);
    }

    @Test
    @DisplayName("should round trip for mid peg")
    void shouldRoundTripForMidPeg() {
        assertThat(PegType.fromWire(PegType.MID_PEG.wireValue())).isEqualTo(PegType.MID_PEG);
    }

    @Test
    @DisplayName("should round trip for market peg")
    void shouldRoundTripForMarketPeg() {
        assertThat(PegType.fromWire(PegType.MARKET_PEG.wireValue())).isEqualTo(PegType.MARKET_PEG);
    }

    @Test
    @DisplayName("should round trip for last peg")
    void shouldRoundTripForLastPeg() {
        assertThat(PegType.fromWire(PegType.LAST_PEG.wireValue())).isEqualTo(PegType.LAST_PEG);
    }

    // --- fromWire() with unknown / out-of-range values returns NONE ---

    @Test
    @DisplayName("should return none for unknown wire value positive")
    void shouldReturnNoneForUnknownWireValuePositive() {
        assertThat(PegType.fromWire((byte) 99)).isEqualTo(PegType.NONE);
    }

    @Test
    @DisplayName("should return none for unknown wire value negative")
    void shouldReturnNoneForUnknownWireValueNegative() {
        assertThat(PegType.fromWire((byte) -1)).isEqualTo(PegType.NONE);
    }

    @Test
    @DisplayName("should return none for wire value just above range")
    void shouldReturnNoneForWireValueJustAboveRange() {
        // T-0065: LOOKUP now extends through wire 5 (LAST_PEG); first
        // out-of-range value is 6.
        assertThat(PegType.fromWire((byte) 6)).isEqualTo(PegType.NONE);
    }

    // --- isNone() ---

    @Test
    @DisplayName("should return true for is none when none")
    void shouldReturnTrueForIsNoneWhenNone() {
        assertThat(PegType.NONE.isNone()).isTrue();
    }

    @Test
    @DisplayName("should return false for is none when not none")
    void shouldReturnFalseForIsNoneWhenNotNone() {
        assertThat(PegType.BID_PEG.isNone()).isFalse();
        assertThat(PegType.ASK_PEG.isNone()).isFalse();
        assertThat(PegType.MID_PEG.isNone()).isFalse();
        assertThat(PegType.MARKET_PEG.isNone()).isFalse();
        assertThat(PegType.LAST_PEG.isNone()).isFalse();
    }
}
