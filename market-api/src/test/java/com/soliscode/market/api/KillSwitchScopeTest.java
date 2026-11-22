/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class KillSwitchScopeTest {

    @Test
    @DisplayName("should round trip every scope through its wire value")
    void shouldRoundTripEveryScopeThroughItsWireValue() {
        for (final KillSwitchScope scope : KillSwitchScope.values()) {
            assertThat(KillSwitchScope.fromWireValue(scope.wireValue())).isEqualTo(scope);
        }
        assertThat(KillSwitchScope.SESSION.wireValue()).isEqualTo(1);
        assertThat(KillSwitchScope.FIRM.wireValue()).isEqualTo(2);
        assertThat(KillSwitchScope.ACCOUNT.wireValue()).isEqualTo(3);
    }

    @Test
    @DisplayName("should return null for unset or unknown wire value")
    void shouldReturnNullForUnsetOrUnknownWireValue() {
        assertThat(KillSwitchScope.fromWireValue(0)).isNull();
        assertThat(KillSwitchScope.fromWireValue(4)).isNull();
    }

    @Test
    @DisplayName("should read the id field matching the scope")
    void shouldReadTheIdFieldMatchingTheScope() {
        AdminCommand command = command(AdminCommandType.BLOCK_TARGET.wireValue());
        assertThat(KillSwitchScope.SESSION.targetId(command)).isEqualTo(11);
        assertThat(KillSwitchScope.FIRM.targetId(command)).isEqualTo(22);
        assertThat(KillSwitchScope.ACCOUNT.targetId(command)).isEqualTo(33);
    }

    @Test
    @DisplayName("should map kill switch command types to their scope")
    void shouldMapKillSwitchCommandTypesToTheirScope() {
        assertThat(KillSwitchScope.ofKillSwitch(AdminCommandType.KILL_SWITCH_SESSION.wireValue()))
                .isEqualTo(KillSwitchScope.SESSION);
        assertThat(KillSwitchScope.ofKillSwitch(AdminCommandType.KILL_SWITCH_FIRM.wireValue()))
                .isEqualTo(KillSwitchScope.FIRM);
        assertThat(KillSwitchScope.ofKillSwitch(AdminCommandType.KILL_SWITCH_ACCOUNT.wireValue()))
                .isEqualTo(KillSwitchScope.ACCOUNT);
        assertThat(KillSwitchScope.ofKillSwitch(AdminCommandType.HALT_INSTRUMENT.wireValue())).isNull();
    }

    private static AdminCommand command(final int type) {
        return new AdminCommand() {
            @Override public int commandType()    { return type; }
            @Override public int sessionId()      { return 11; }
            @Override public int instrumentId()   { return -1; }
            @Override public int firmId()         { return 22; }
            @Override public int accountId()      { return 33; }
            @Override public long parameter()     { return 0L; }
            @Override public long correlationId() { return 1L; }
        };
    }
}
