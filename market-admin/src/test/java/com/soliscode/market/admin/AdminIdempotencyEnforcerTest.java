/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.AdminCommandType;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class AdminIdempotencyEnforcerTest {

    private final AdminIdempotencyEnforcer enforcer = new AdminIdempotencyEnforcer();

    private SimpleAdminCommand commandWithType(final int type) {
        return new SimpleAdminCommand().withCommandType(type);
    }

    @Test
    @DisplayName("should always forward kill switch commands")
    void shouldAlwaysForwardKillSwitchCommands() {
        assertThat(enforcer.shouldForward(
            commandWithType(AdminCommandType.KILL_SWITCH_SESSION.wireValue()))).isTrue();
        assertThat(enforcer.shouldForward(
            commandWithType(AdminCommandType.KILL_SWITCH_FIRM.wireValue()))).isTrue();
        assertThat(enforcer.shouldForward(
            commandWithType(AdminCommandType.KILL_SWITCH_ACCOUNT.wireValue()))).isTrue();
    }

    @Test
    @DisplayName("should always forward unblock command")
    void shouldAlwaysForwardUnblockCommand() {
        assertThat(enforcer.shouldForward(
            commandWithType(AdminCommandType.UNBLOCK_TARGET.wireValue()))).isTrue();
    }

    @Test
    @DisplayName("should forward instrument state commands")
    void shouldForwardInstrumentStateCommands() {
        assertThat(enforcer.shouldForward(
            commandWithType(AdminCommandType.HALT_INSTRUMENT.wireValue()))).isTrue();
        assertThat(enforcer.shouldForward(
            commandWithType(AdminCommandType.RESUME_INSTRUMENT.wireValue()))).isTrue();
        assertThat(enforcer.shouldForward(
            commandWithType(AdminCommandType.SUSPEND_INSTRUMENT.wireValue()))).isTrue();
    }

    @Test
    @DisplayName("should forward query commands")
    void shouldForwardQueryCommands() {
        assertThat(enforcer.shouldForward(
            commandWithType(AdminCommandType.QUERY_INSTRUMENT_STATE.wireValue()))).isTrue();
        assertThat(enforcer.shouldForward(
            commandWithType(AdminCommandType.QUERY_SYSTEM_HEALTH.wireValue()))).isTrue();
    }
}
