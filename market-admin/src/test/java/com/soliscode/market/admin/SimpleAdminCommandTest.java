package com.soliscode.market.admin;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class SimpleAdminCommandTest {

    @Test
    void should_defaultAllFieldsToZero() {
        SimpleAdminCommand cmd = new SimpleAdminCommand();
        assertThat(cmd.commandType()).isEqualTo(0);
        assertThat(cmd.sessionId()).isEqualTo(0);
        assertThat(cmd.instrumentId()).isEqualTo(0);
        assertThat(cmd.firmId()).isEqualTo(0);
        assertThat(cmd.accountId()).isEqualTo(0);
        assertThat(cmd.parameter()).isEqualTo(0L);
        assertThat(cmd.correlationId()).isEqualTo(0L);
    }

    @Test
    void should_setFieldsViaBuilder() {
        SimpleAdminCommand cmd = new SimpleAdminCommand()
            .withCommandType(7)
            .withSessionId(42)
            .withInstrumentId(5)
            .withFirmId(10)
            .withAccountId(20)
            .withParameter(999L)
            .withCorrelationId(123L);

        assertThat(cmd.commandType()).isEqualTo(7);
        assertThat(cmd.sessionId()).isEqualTo(42);
        assertThat(cmd.instrumentId()).isEqualTo(5);
        assertThat(cmd.firmId()).isEqualTo(10);
        assertThat(cmd.accountId()).isEqualTo(20);
        assertThat(cmd.parameter()).isEqualTo(999L);
        assertThat(cmd.correlationId()).isEqualTo(123L);
    }

    @Test
    void should_supportThreeArgConstructor() {
        SimpleAdminCommand cmd = new SimpleAdminCommand(1, 5, 42L);
        assertThat(cmd.commandType()).isEqualTo(1);
        assertThat(cmd.instrumentId()).isEqualTo(5);
        assertThat(cmd.correlationId()).isEqualTo(42L);
    }

    @Test
    void should_returnSelfFromBuilderMethods() {
        SimpleAdminCommand cmd = new SimpleAdminCommand();
        assertThat(cmd.withCommandType(1)).isSameAs(cmd);
        assertThat(cmd.withSessionId(2)).isSameAs(cmd);
    }
}
