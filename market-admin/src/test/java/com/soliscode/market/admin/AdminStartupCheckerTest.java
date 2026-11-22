/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.AdminCommand;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.AdminResponse;
import com.soliscode.market.api.AdminResponseStatus;
import com.soliscode.market.transport.admin.AdminTimeoutException;
import com.soliscode.market.transport.admin.AdminTransport;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import static org.assertj.core.api.Assertions.assertThat;

/// `AdminStartupChecker` (Rule KS-15): one QUERY_BLOCKED to the session layer at start-up, a WARN
/// naming the blocked targets when there are any, and never a failure of the start-up itself.
@Tag("unit")
class AdminStartupCheckerTest {

    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private final Logger logger = (Logger) LoggerFactory.getLogger(AdminStartupChecker.class);

    @BeforeEach
    void attach() {
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void detach() {
        logger.detachAppender(appender);
    }

    @Test
    @DisplayName("blocked targets are reported with a KS-15 warning")
    void blockedTargetsAreReportedWithAWarning() {
        StubTransport session = new StubTransport(AdminResponseStatus.OK.wireValue(), "[\"FIRM:7\"]");

        new AdminStartupChecker(session, new AdminCorrelationIdGenerator()).check();

        assertThat(session.sent).hasSize(1);
        assertThat(session.sent.get(0).commandType()).isEqualTo(AdminCommandType.QUERY_BLOCKED.wireValue());
        assertThat(session.sent.get(0).instrumentId()).isEqualTo(-1);
        assertThat(events(Level.WARN)).containsExactly("KS-15: Blocked targets detected on startup: [\"FIRM:7\"]");
    }

    @ParameterizedTest(name = "payload \"{0}\" means none")
    @ValueSource(strings = {"", "  ", "[]", "{}"})
    @DisplayName("an empty answer means no blocked targets")
    void anEmptyAnswerMeansNoBlockedTargets(final String payload) {
        StubTransport session = new StubTransport(AdminResponseStatus.OK.wireValue(), payload);

        new AdminStartupChecker(session, new AdminCorrelationIdGenerator()).check();

        assertThat(events(Level.WARN)).isEmpty();
        assertThat(events(Level.INFO)).containsExactly("AdminStartupChecker: no blocked targets found");
    }

    @Test
    @DisplayName("a refused query is warned with its status")
    void aRefusedQueryIsWarnedWithItsStatus() {
        StubTransport session = new StubTransport(AdminResponseStatus.NOT_LEADER.wireValue(), "[\"FIRM:7\"]");

        new AdminStartupChecker(session, new AdminCorrelationIdGenerator()).check();

        assertThat(events(Level.WARN)).containsExactly("AdminStartupChecker: QUERY_BLOCKED returned status=5");
    }

    @Test
    @DisplayName("a failed query is warned and does not fail the start-up")
    void aFailedQueryIsWarnedAndDoesNotFailTheStartUp() {
        StubTransport session = new StubTransport(AdminResponseStatus.OK.wireValue(), "");
        session.timeout = true;

        new AdminStartupChecker(session, new AdminCorrelationIdGenerator()).check();

        assertThat(events(Level.WARN)).singleElement().asString()
                .startsWith("AdminStartupChecker: failed to query blocked targets: ");
    }

    private List<String> events(final Level level) {
        List<String> out = new ArrayList<>();
        for (final ILoggingEvent e : appender.list) {
            if (e.getLevel() == level) {
                out.add(e.getFormattedMessage());
            }
        }
        return out;
    }

    /// Answers every command with one status and payload, or times out.
    private static final class StubTransport implements AdminTransport {
        private final List<AdminCommand> sent = new ArrayList<>();
        private final int status;
        private final String payload;
        private boolean timeout;

        StubTransport(final int statusArg, final String payloadArg) {
            this.status = statusArg;
            this.payload = payloadArg;
        }

        @Override
        public AdminResponse send(final AdminCommand command) {
            if (timeout) {
                throw new AdminTimeoutException("session", 5000);
            }
            sent.add(command);
            return new SimpleAdminResponse(status, command.correlationId(), 1L, payload);
        }

        @Override
        public String targetName() {
            return "session";
        }

        @Override
        public void close() {
        }
    }
}
