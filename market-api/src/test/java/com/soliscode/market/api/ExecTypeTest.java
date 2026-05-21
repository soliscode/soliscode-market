package com.soliscode.market.api;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class ExecTypeTest {

    @Test
    void should_haveCorrectWireValue_forNew() {
        assertThat(ExecType.NEW.wireValue()).isEqualTo(0);
    }

    @Test
    void should_haveCorrectWireValue_forPartialFill() {
        assertThat(ExecType.PARTIAL_FILL.wireValue()).isEqualTo(1);
    }

    @Test
    void should_haveCorrectWireValue_forFill() {
        assertThat(ExecType.FILL.wireValue()).isEqualTo(2);
    }

    @Test
    void should_haveCorrectWireValue_forCancelled() {
        // SBE wire value is 3, not FIX '4'
        assertThat(ExecType.CANCELLED.wireValue()).isEqualTo(3);
    }

    @Test
    void should_haveCorrectWireValue_forRejected() {
        // SBE wire value is 4, not FIX '8'
        assertThat(ExecType.REJECTED.wireValue()).isEqualTo(4);
    }

    @Test
    void should_haveCorrectWireValue_forReplace() {
        assertThat(ExecType.REPLACE.wireValue()).isEqualTo(5);
    }

    @Test
    void should_haveCorrectWireValue_forExpired() {
        assertThat(ExecType.EXPIRED.wireValue()).isEqualTo(6);
    }

    @Test
    void should_haveNoDuplicateWireValues() {
        Set<Integer> wireValues = Arrays.stream(ExecType.values())
                .map(ExecType::wireValue)
                .collect(Collectors.toSet());
        assertThat(wireValues).hasSize(ExecType.values().length);
    }
}
