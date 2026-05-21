package com.soliscode.market.api;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class CommandTypeTest {

    @Test
    void should_haveCorrectWireValue_forNewOrder() {
        assertThat(CommandType.NEW_ORDER.wireValue()).isEqualTo(1);
    }

    @Test
    void should_haveCorrectWireValue_forCancel() {
        assertThat(CommandType.CANCEL.wireValue()).isEqualTo(2);
    }

    @Test
    void should_haveCorrectWireValue_forCancelReplace() {
        assertThat(CommandType.CANCEL_REPLACE.wireValue()).isEqualTo(3);
    }

    @Test
    void should_haveCorrectWireValue_forCancelAll() {
        assertThat(CommandType.CANCEL_ALL.wireValue()).isEqualTo(4);
    }

    @Test
    void should_haveCorrectWireValue_forStateTransition() {
        assertThat(CommandType.STATE_TRANSITION.wireValue()).isEqualTo(5);
    }

    @Test
    void should_haveCorrectWireValue_forKillSwitchSession() {
        assertThat(CommandType.KILL_SWITCH_SESSION.wireValue()).isEqualTo(6);
    }

    @Test
    void should_haveCorrectWireValue_forKillSwitchFirm() {
        assertThat(CommandType.KILL_SWITCH_FIRM.wireValue()).isEqualTo(7);
    }

    @Test
    void should_haveCorrectWireValue_forKillSwitchAccount() {
        assertThat(CommandType.KILL_SWITCH_ACCOUNT.wireValue()).isEqualTo(8);
    }

    @Test
    void should_haveCorrectWireValue_forEodCut() {
        assertThat(CommandType.EOD_CUT.wireValue()).isEqualTo(9);
    }

    @Test
    void should_haveNoDuplicateWireValues() {
        Set<Integer> wireValues = Arrays.stream(CommandType.values())
                .map(CommandType::wireValue)
                .collect(Collectors.toSet());
        assertThat(wireValues).hasSize(CommandType.values().length);
    }
}
