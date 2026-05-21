package com.soliscode.market.admin;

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
    void should_alwaysForward_killSwitchCommands() {
        assertThat(enforcer.shouldForward(
            commandWithType(AdminCommandType.KILL_SWITCH_SESSION.wireValue()))).isTrue();
        assertThat(enforcer.shouldForward(
            commandWithType(AdminCommandType.KILL_SWITCH_FIRM.wireValue()))).isTrue();
        assertThat(enforcer.shouldForward(
            commandWithType(AdminCommandType.KILL_SWITCH_ACCOUNT.wireValue()))).isTrue();
    }

    @Test
    void should_alwaysForward_unblockCommand() {
        assertThat(enforcer.shouldForward(
            commandWithType(AdminCommandType.UNBLOCK_TARGET.wireValue()))).isTrue();
    }

    @Test
    void should_forward_instrumentStateCommands() {
        assertThat(enforcer.shouldForward(
            commandWithType(AdminCommandType.HALT_INSTRUMENT.wireValue()))).isTrue();
        assertThat(enforcer.shouldForward(
            commandWithType(AdminCommandType.RESUME_INSTRUMENT.wireValue()))).isTrue();
        assertThat(enforcer.shouldForward(
            commandWithType(AdminCommandType.SUSPEND_INSTRUMENT.wireValue()))).isTrue();
    }

    @Test
    void should_forward_queryCommands() {
        assertThat(enforcer.shouldForward(
            commandWithType(AdminCommandType.QUERY_INSTRUMENT_STATE.wireValue()))).isTrue();
        assertThat(enforcer.shouldForward(
            commandWithType(AdminCommandType.QUERY_SYSTEM_HEALTH.wireValue()))).isTrue();
    }
}
