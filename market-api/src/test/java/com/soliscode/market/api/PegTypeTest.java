package com.soliscode.market.api;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class PegTypeTest {

    // --- wireValue() ---

    @Test
    void should_haveCorrectWireValue_forNone() {
        assertThat(PegType.NONE.wireValue()).isEqualTo((byte) 0);
    }

    @Test
    void should_haveCorrectWireValue_forBidPeg() {
        assertThat(PegType.BID_PEG.wireValue()).isEqualTo((byte) 1);
    }

    @Test
    void should_haveCorrectWireValue_forAskPeg() {
        assertThat(PegType.ASK_PEG.wireValue()).isEqualTo((byte) 2);
    }

    @Test
    void should_haveCorrectWireValue_forMidPeg() {
        assertThat(PegType.MID_PEG.wireValue()).isEqualTo((byte) 3);
    }

    @Test
    void should_haveCorrectWireValue_forMarketPeg() {
        assertThat(PegType.MARKET_PEG.wireValue()).isEqualTo((byte) 4);
    }

    @Test
    void should_haveCorrectWireValue_forLastPeg() {
        // T-0065 added LAST_PEG at wire 5.
        assertThat(PegType.LAST_PEG.wireValue()).isEqualTo((byte) 5);
    }

    @Test
    void should_haveNoDuplicateWireValues() {
        Set<Byte> wireValues = Arrays.stream(PegType.values())
                .map(PegType::wireValue)
                .collect(Collectors.toSet());
        assertThat(wireValues).hasSize(PegType.values().length);
    }

    // --- fromWire() round-trips ---

    @Test
    void should_roundTrip_forNone() {
        assertThat(PegType.fromWire(PegType.NONE.wireValue())).isEqualTo(PegType.NONE);
    }

    @Test
    void should_roundTrip_forBidPeg() {
        assertThat(PegType.fromWire(PegType.BID_PEG.wireValue())).isEqualTo(PegType.BID_PEG);
    }

    @Test
    void should_roundTrip_forAskPeg() {
        assertThat(PegType.fromWire(PegType.ASK_PEG.wireValue())).isEqualTo(PegType.ASK_PEG);
    }

    @Test
    void should_roundTrip_forMidPeg() {
        assertThat(PegType.fromWire(PegType.MID_PEG.wireValue())).isEqualTo(PegType.MID_PEG);
    }

    @Test
    void should_roundTrip_forMarketPeg() {
        assertThat(PegType.fromWire(PegType.MARKET_PEG.wireValue())).isEqualTo(PegType.MARKET_PEG);
    }

    @Test
    void should_roundTrip_forLastPeg() {
        assertThat(PegType.fromWire(PegType.LAST_PEG.wireValue())).isEqualTo(PegType.LAST_PEG);
    }

    // --- fromWire() with unknown / out-of-range values returns NONE ---

    @Test
    void should_returnNone_forUnknownWireValue_positive() {
        assertThat(PegType.fromWire((byte) 99)).isEqualTo(PegType.NONE);
    }

    @Test
    void should_returnNone_forUnknownWireValue_negative() {
        assertThat(PegType.fromWire((byte) -1)).isEqualTo(PegType.NONE);
    }

    @Test
    void should_returnNone_forWireValue_justAboveRange() {
        // T-0065: LOOKUP now extends through wire 5 (LAST_PEG); first
        // out-of-range value is 6.
        assertThat(PegType.fromWire((byte) 6)).isEqualTo(PegType.NONE);
    }

    // --- isNone() ---

    @Test
    void should_returnTrue_forIsNone_whenNone() {
        assertThat(PegType.NONE.isNone()).isTrue();
    }

    @Test
    void should_returnFalse_forIsNone_whenNotNone() {
        assertThat(PegType.BID_PEG.isNone()).isFalse();
        assertThat(PegType.ASK_PEG.isNone()).isFalse();
        assertThat(PegType.MID_PEG.isNone()).isFalse();
        assertThat(PegType.MARKET_PEG.isNone()).isFalse();
        assertThat(PegType.LAST_PEG.isNone()).isFalse();
    }
}
