package com.soliscode.market.admin;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.AdminCommandType;

import static org.assertj.core.api.Assertions.assertThatCode;

@Tag("unit")
class AdminCommandLoggerTest {

    private final AdminCommandLogger logger = new AdminCommandLogger();

    @Test
    void should_logWithoutException_forValidCommandAndResponse() {
        SimpleAdminCommand cmd = new SimpleAdminCommand()
            .withCommandType(AdminCommandType.HALT_INSTRUMENT.wireValue())
            .withInstrumentId(1)
            .withCorrelationId(42L);
        SimpleAdminResponse resp = SimpleAdminResponse.ok(42L, 100L);
        assertThatCode(() -> logger.log(cmd, resp, "ADMIN@127.0.0.1:54321", System.nanoTime()))
            .doesNotThrowAnyException();
    }

    @Test
    void should_handleUnknownCommandType() {
        SimpleAdminCommand cmd = new SimpleAdminCommand().withCommandType(999);
        SimpleAdminResponse resp = SimpleAdminResponse.ok(1L, 0L);
        assertThatCode(() -> logger.log(cmd, resp, "operator", System.nanoTime()))
            .doesNotThrowAnyException();
    }

    @Test
    void should_handleUnknownResponseStatus() {
        SimpleAdminCommand cmd = new SimpleAdminCommand()
            .withCommandType(AdminCommandType.HALT_INSTRUMENT.wireValue());
        SimpleAdminResponse resp = new SimpleAdminResponse(999, 1L, 0L, "");
        assertThatCode(() -> logger.log(cmd, resp, "operator", System.nanoTime()))
            .doesNotThrowAnyException();
    }

    @Test
    void should_handleErrorResponse() {
        SimpleAdminCommand cmd = new SimpleAdminCommand()
            .withCommandType(AdminCommandType.HALT_INSTRUMENT.wireValue())
            .withCorrelationId(1L);
        SimpleAdminResponse resp = SimpleAdminResponse.error(1L, "failure");
        assertThatCode(() -> logger.log(cmd, resp, "ADMIN@127.0.0.1", System.nanoTime()))
            .doesNotThrowAnyException();
    }

    @Test
    void should_logAllAdminCommandTypes() {
        for (AdminCommandType type : AdminCommandType.values()) {
            SimpleAdminCommand cmd = new SimpleAdminCommand()
                .withCommandType(type.wireValue())
                .withCorrelationId(1L);
            SimpleAdminResponse resp = SimpleAdminResponse.ok(1L, 0L);
            assertThatCode(() -> logger.log(cmd, resp, "op", System.nanoTime()))
                .doesNotThrowAnyException();
        }
    }
}
