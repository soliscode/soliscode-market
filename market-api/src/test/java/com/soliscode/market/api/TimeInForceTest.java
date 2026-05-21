package com.soliscode.market.api;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class TimeInForceTest {

    @Test
    void should_haveCorrectWireValue_forDay() {
        assertThat(TimeInForce.DAY.wireValue()).isEqualTo(0);
    }

    @Test
    void should_haveCorrectWireValue_forGtc() {
        assertThat(TimeInForce.GTC.wireValue()).isEqualTo(1);
    }

    @Test
    void should_haveCorrectWireValue_forOpg() {
        assertThat(TimeInForce.OPG.wireValue()).isEqualTo(2);
    }

    @Test
    void should_haveCorrectWireValue_forIoc() {
        assertThat(TimeInForce.IOC.wireValue()).isEqualTo(3);
    }

    @Test
    void should_haveCorrectWireValue_forFok() {
        assertThat(TimeInForce.FOK.wireValue()).isEqualTo(4);
    }

    @Test
    void should_haveCorrectWireValue_forClo() {
        assertThat(TimeInForce.CLO.wireValue()).isEqualTo(5);
    }

    @Test
    void should_haveCorrectWireValue_forGtd() {
        assertThat(TimeInForce.GTD.wireValue()).isEqualTo(6);
    }

    @Test
    void should_haveNoDuplicateWireValues() {
        Set<Integer> wireValues = Arrays.stream(TimeInForce.values())
                .map(TimeInForce::wireValue)
                .collect(Collectors.toSet());
        assertThat(wireValues).hasSize(TimeInForce.values().length);
    }
}
