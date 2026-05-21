package com.soliscode.market.api;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class EventTypeTest {

    @Test
    void should_haveCorrectWireValue_forExecReport() {
        assertThat(EventType.EXEC_REPORT.wireValue()).isEqualTo(1);
    }

    @Test
    void should_haveCorrectWireValue_forBookChanged() {
        assertThat(EventType.BOOK_CHANGED.wireValue()).isEqualTo(2);
    }

    @Test
    void should_haveCorrectWireValue_forPriceReference() {
        assertThat(EventType.PRICE_REFERENCE.wireValue()).isEqualTo(3);
    }

    @Test
    void should_haveCorrectWireValue_forBustCorrection() {
        // Feature 022
        assertThat(EventType.BUST_CORRECTION.wireValue()).isEqualTo(4);
    }

    @Test
    void should_haveCorrectWireValue_forPhaseChange() {
        // Feature 016
        assertThat(EventType.PHASE_CHANGE.wireValue()).isEqualTo(5);
    }

    @Test
    void should_haveCorrectWireValue_forKillSwitchAck() {
        // Feature 020
        assertThat(EventType.KILL_SWITCH_ACK.wireValue()).isEqualTo(6);
    }

    @Test
    void should_haveNoDuplicateWireValues() {
        Set<Integer> wireValues = Arrays.stream(EventType.values())
                .map(EventType::wireValue)
                .collect(Collectors.toSet());
        assertThat(wireValues).hasSize(EventType.values().length);
    }
}
