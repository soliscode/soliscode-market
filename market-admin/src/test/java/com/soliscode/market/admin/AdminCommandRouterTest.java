/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.soliscode.market.api.AdminCommand;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.AdminResponse;
import com.soliscode.market.api.AdminResponseStatus;
import com.soliscode.market.api.KillSwitchScope;
import com.soliscode.market.transport.admin.AdminTimeoutException;
import com.soliscode.market.transport.admin.AdminTransport;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class AdminCommandRouterTest {

    private RecordingTransport sequencerTransport;
    private RecordingTransport sessionTransport;
    private RecordingTransport matchingTransport;
    private RecordingTransport marketDataTransport;
    private AdminCommandRouter router;

    @BeforeEach
    public void setUp() {
        sequencerTransport = new RecordingTransport("sequencer");
        sessionTransport = new RecordingTransport("session");
        matchingTransport = new RecordingTransport("matching");
        marketDataTransport = new RecordingTransport("marketdata");

        AdminCommandLogger logger = new AdminCommandLogger();
        AdminHealthAggregator healthAggregator = new AdminHealthAggregator(
            sequencerTransport, sessionTransport, matchingTransport, marketDataTransport, 5000);
        AdminCorrelationIdGenerator correlationIdGen = new AdminCorrelationIdGenerator();

        router = new AdminCommandRouter(
            sequencerTransport, sessionTransport, matchingTransport,
            marketDataTransport, logger, healthAggregator, correlationIdGen);
    }

    /// T-0238: `END_OF_DAY` goes to the end-of-day target of this process and is audited like
    /// every other mutation; with no such target it is answered "not found".
    @Test
    @DisplayName("end of day goes to its target and is audited")
    void endOfDayGoesToItsTargetAndIsAudited() {
        java.util.List<String> audited = new java.util.ArrayList<>();
        java.util.List<Long> received = new java.util.ArrayList<>();
        AdminCommandRouter auditing = new AdminCommandRouter(sequencerTransport, sessionTransport,
            matchingTransport, marketDataTransport, new AdminCommandLogger(),
            new AdminHealthAggregator(sequencerTransport, sessionTransport, matchingTransport,
                marketDataTransport, 5000),
            new AdminCorrelationIdGenerator(),
            (command, response) -> audited.add(command.commandType() + ":" + response.status()));
        SimpleAdminCommand endOfDay = new SimpleAdminCommand()
            .withCommandType(AdminCommandType.END_OF_DAY.wireValue()).withParameter(20260105L)
            .withCorrelationId(4L);

        com.soliscode.market.api.AdminResponse noTarget = auditing.route(endOfDay, "op");
        org.assertj.core.api.Assertions.assertThat(noTarget.status())
            .isEqualTo(com.soliscode.market.api.AdminResponseStatus.NOT_FOUND.wireValue());

        auditing.setEndOfDayTransport(new com.soliscode.market.transport.admin.AdminTransport() {
            @Override
            public com.soliscode.market.api.AdminResponse send(final com.soliscode.market.api.AdminCommand command) {
                received.add(command.parameter());
                return SimpleAdminResponse.ok(command.correlationId(), 0L);
            }

            @Override
            public String targetName() {
                return "end-of-day";
            }

            @Override
            public void close() {
            }
        });
        com.soliscode.market.api.AdminResponse routed = auditing.route(endOfDay, "op");

        org.assertj.core.api.Assertions.assertThat(routed.status())
            .isEqualTo(com.soliscode.market.api.AdminResponseStatus.OK.wireValue());
        org.assertj.core.api.Assertions.assertThat(received).containsExactly(20260105L);
        org.assertj.core.api.Assertions.assertThat(audited).as("both attempts are on the audit trail")
            .containsExactly(AdminCommandType.END_OF_DAY.wireValue() + ":"
                    + com.soliscode.market.api.AdminResponseStatus.NOT_FOUND.wireValue(),
                AdminCommandType.END_OF_DAY.wireValue() + ":"
                    + com.soliscode.market.api.AdminResponseStatus.OK.wireValue());
    }

    @Test
    @DisplayName("every mutation is audited with its outcome but not a query")
    void everyMutationIsAuditedWithItsOutcomeButNotAQuery() {
        java.util.List<String> audited = new java.util.ArrayList<>();
        AdminCommandRouter auditing = new AdminCommandRouter(sequencerTransport, sessionTransport,
            matchingTransport, marketDataTransport, new AdminCommandLogger(),
            new AdminHealthAggregator(sequencerTransport, sessionTransport, matchingTransport,
                marketDataTransport, 5000),
            new AdminCorrelationIdGenerator(),
            (command, response) -> audited.add(command.commandType() + ":" + command.reason() + ":"
                + response.status()));

        auditing.route(new SimpleAdminCommand().withCommandType(AdminCommandType.HALT_INSTRUMENT.wireValue())
            .withReason("news").withCorrelationId(1L), "op");
        auditing.route(new SimpleAdminCommand().withCommandType(AdminCommandType.KILL_SWITCH_FIRM.wireValue())
            .withFirmId(3).withReason("runaway").withCorrelationId(2L), "op");
        auditing.route(new SimpleAdminCommand().withCommandType(
            AdminCommandType.QUERY_INSTRUMENT_STATE.wireValue()).withCorrelationId(3L), "op");

        assertThat(audited).containsExactly(
            AdminCommandType.HALT_INSTRUMENT.wireValue() + ":news:0",
            AdminCommandType.KILL_SWITCH_FIRM.wireValue() + ":runaway:0");
    }

    @Test
    @DisplayName("should route halt instrument to sequencer")
    void shouldRouteHaltInstrumentToSequencer() {
        SimpleAdminCommand cmd = new SimpleAdminCommand()
            .withCommandType(AdminCommandType.HALT_INSTRUMENT.wireValue())
            .withCorrelationId(1L);
        router.route(cmd, "op");
        assertThat(sequencerTransport.lastCommand).isNotNull();
        assertThat(java.util.Objects.requireNonNull(sequencerTransport.lastCommand).commandType())
            .isEqualTo(AdminCommandType.HALT_INSTRUMENT.wireValue());
    }

    @Test
    @DisplayName("should route suspend participant to session")
    void shouldRouteSuspendParticipantToSession() {
        SimpleAdminCommand cmd = new SimpleAdminCommand()
            .withCommandType(AdminCommandType.SUSPEND_PARTICIPANT.wireValue())
            .withCorrelationId(1L);
        router.route(cmd, "op");
        assertThat(sessionTransport.lastCommand).isNotNull();
    }

    @Test
    @DisplayName("should route query instrument state to matching")
    void shouldRouteQueryInstrumentStateToMatching() {
        SimpleAdminCommand cmd = new SimpleAdminCommand()
            .withCommandType(AdminCommandType.QUERY_INSTRUMENT_STATE.wireValue())
            .withCorrelationId(1L);
        router.route(cmd, "op");
        assertThat(matchingTransport.lastCommand).isNotNull();
    }

    @Test
    @DisplayName("should route kill switch to session then sequencer")
    void shouldRouteKillSwitchToSessionThenSequencer() {
        SimpleAdminCommand cmd = new SimpleAdminCommand()
            .withCommandType(AdminCommandType.KILL_SWITCH_SESSION.wireValue())
            .withSessionId(42)
            .withCorrelationId(1L);
        router.route(cmd, "op");
        // Session gets BLOCK_TARGET first
        assertThat(sessionTransport.lastCommand).isNotNull();
        assertThat(java.util.Objects.requireNonNull(sessionTransport.lastCommand).commandType())
            .isEqualTo(AdminCommandType.BLOCK_TARGET.wireValue());
        // Sequencer gets the kill switch
        assertThat(sequencerTransport.lastCommand).isNotNull();
        assertThat(java.util.Objects.requireNonNull(sequencerTransport.lastCommand).commandType())
            .isEqualTo(AdminCommandType.KILL_SWITCH_SESSION.wireValue());
    }

    @Test
    @DisplayName("should block exactly the killed target with its scope")
    void shouldBlockExactlyTheKilledTargetWithItsScope() {
        router.route(new SimpleAdminCommand()
            .withCommandType(AdminCommandType.KILL_SWITCH_SESSION.wireValue())
            .withSessionId(42).withCorrelationId(1L), "op");
        AdminCommand block = java.util.Objects.requireNonNull(sessionTransport.lastCommand);
        assertThat(block.parameter()).isEqualTo(KillSwitchScope.SESSION.wireValue());
        assertThat(block.sessionId()).isEqualTo(42);

        router.route(new SimpleAdminCommand()
            .withCommandType(AdminCommandType.KILL_SWITCH_FIRM.wireValue())
            .withFirmId(5).withCorrelationId(2L), "op");
        block = java.util.Objects.requireNonNull(sessionTransport.lastCommand);
        assertThat(block.parameter()).isEqualTo(KillSwitchScope.FIRM.wireValue());
        assertThat(block.firmId()).isEqualTo(5);

        router.route(new SimpleAdminCommand()
            .withCommandType(AdminCommandType.KILL_SWITCH_ACCOUNT.wireValue())
            .withAccountId(9).withCorrelationId(3L), "op");
        block = java.util.Objects.requireNonNull(sessionTransport.lastCommand);
        assertThat(block.parameter()).isEqualTo(KillSwitchScope.ACCOUNT.wireValue());
        assertThat(block.accountId()).isEqualTo(9);
    }

    @Test
    @DisplayName("should route unblock to session then sequencer")
    void shouldRouteUnblockToSessionThenSequencer() {
        router.route(new SimpleAdminCommand()
            .withCommandType(AdminCommandType.UNBLOCK_TARGET.wireValue())
            .withParameter(KillSwitchScope.FIRM.wireValue())
            .withFirmId(5).withCorrelationId(1L), "op");
        assertThat(java.util.Objects.requireNonNull(sessionTransport.lastCommand).commandType())
            .isEqualTo(AdminCommandType.UNBLOCK_TARGET.wireValue());
        AdminCommand sequenced = java.util.Objects.requireNonNull(sequencerTransport.lastCommand);
        assertThat(sequenced.commandType()).isEqualTo(AdminCommandType.UNBLOCK_TARGET.wireValue());
        assertThat(sequenced.firmId()).isEqualTo(5);
    }

    @Test
    @DisplayName("should not sequence unblock when session layer rejects it")
    void shouldNotSequenceUnblockWhenSessionLayerRejectsIt() {
        sessionTransport.responseStatus = AdminResponseStatus.ERROR.wireValue();
        AdminResponse response = router.route(new SimpleAdminCommand()
            .withCommandType(AdminCommandType.UNBLOCK_TARGET.wireValue())
            .withCorrelationId(1L), "op");
        assertThat(response.status()).isEqualTo(AdminResponseStatus.ERROR.wireValue());
        assertThat(sequencerTransport.lastCommand).isNull();
    }

    @Test
    @DisplayName("should return timeout response when transport times out")
    void shouldReturnTimeoutResponseWhenTransportTimesOut() {
        sequencerTransport.shouldTimeout = true;
        SimpleAdminCommand cmd = new SimpleAdminCommand()
            .withCommandType(AdminCommandType.HALT_INSTRUMENT.wireValue())
            .withCorrelationId(1L);
        AdminResponse response = router.route(cmd, "op");
        assertThat(response.status()).isEqualTo(AdminResponseStatus.TIMEOUT.wireValue());
    }

    @Test
    @DisplayName("should return not found response for unknown command type")
    void shouldReturnNotFoundResponseForUnknownCommandType() {
        SimpleAdminCommand cmd = new SimpleAdminCommand()
            .withCommandType(99)
            .withCorrelationId(1L);
        AdminResponse response = router.route(cmd, "op");
        assertThat(response.status()).isEqualTo(AdminResponseStatus.NOT_FOUND.wireValue());
    }

    @Test
    @DisplayName("should route session queries to session")
    void shouldRouteSessionQueriesToSession() {
        for (final int type : new int[]{23, 24, 25}) {
            sessionTransport.lastCommand = null;
            SimpleAdminCommand cmd = new SimpleAdminCommand()
                .withCommandType(type)
                .withCorrelationId(1L);
            router.route(cmd, "op");
            assertThat(sessionTransport.lastCommand).isNotNull();
        }
    }

    @Test
    @DisplayName("should proceed with kill switch even if block target fails")
    void shouldProceedWithKillSwitchEvenIfBlockTargetFails() {
        sessionTransport.responseStatus = AdminResponseStatus.ERROR.wireValue();
        SimpleAdminCommand cmd = new SimpleAdminCommand()
            .withCommandType(AdminCommandType.KILL_SWITCH_SESSION.wireValue())
            .withCorrelationId(1L);
        AdminResponse response = router.route(cmd, "op");
        // Should still reach sequencer and return its response
        assertThat(sequencerTransport.lastCommand).isNotNull();
        assertThat(response.status()).isEqualTo(AdminResponseStatus.OK.wireValue());
    }

    /// Each wire range goes to its own target, and a type outside every range has none: sequenced
    /// 1–9 and 30–31, session 10–14 and 23–25, matching queries 20–22.
    @ParameterizedTest(name = "commandType {0} goes to {1}")
    @CsvSource({
        "1, sequencer", "6, sequencer", "30, sequencer", "31, sequencer",
        "10, session", "14, session", "23, session", "25, session",
        "20, matching", "22, matching",
        "0, none", "15, none", "19, none", "27, none", "29, none", "32, none"
    })
    @DisplayName("routes each command type range to its target")
    void routesEachCommandTypeRangeToItsTarget(final int commandType, final String target) {
        SimpleAdminCommand cmd = new SimpleAdminCommand()
            .withCommandType(commandType)
            .withCorrelationId(9L);

        AdminResponse response = router.route(cmd, "op");

        java.util.Map<String, RecordingTransport> transports = java.util.Map.of(
            "sequencer", sequencerTransport, "session", sessionTransport, "matching", matchingTransport,
            "marketdata", marketDataTransport);
        for (final java.util.Map.Entry<String, RecordingTransport> e : transports.entrySet()) {
            if (e.getKey().equals(target)) {
                assertThat(e.getValue().lastCommand).as(e.getKey()).isSameAs(cmd);
            } else {
                assertThat(e.getValue().lastCommand).as(e.getKey()).isNull();
            }
        }
        int expected = target.equals("none")
            ? AdminResponseStatus.NOT_FOUND.wireValue() : AdminResponseStatus.OK.wireValue();
        assertThat(response.status()).isEqualTo(expected);
    }

    /// Simple stub transport that records the last command sent.
    @Test
    @DisplayName("T-0587: BREACH_RELEASE goes to the session layer, which serves it on the deciding gateway")
    void breachReleaseGoesToTheSessionLayer() {
        SimpleAdminCommand release = new SimpleAdminCommand()
            .withCommandType(AdminCommandType.BREACH_RELEASE.wireValue()).withFirmId(7).withParameter(2L)
            .withCorrelationId(5L);

        AdminResponse response = router.route(release, "op");

        assertThat(response.status()).isEqualTo(AdminResponseStatus.OK.wireValue());
        assertThat(sessionTransport.lastCommand).isSameAs(release);
        assertThat(sequencerTransport.lastCommand).isNull();
    }

    static class RecordingTransport implements AdminTransport {
        @Nullable AdminCommand lastCommand;
        boolean shouldTimeout;
        int responseStatus = AdminResponseStatus.OK.wireValue();
        private final String name;

        RecordingTransport(final String nameArg) { this.name = nameArg; }

        @Override
        public AdminResponse send(final AdminCommand command) {
            if (shouldTimeout) {
                throw new AdminTimeoutException(name, 5000);
            }
            lastCommand = command;
            return new SimpleAdminResponse(responseStatus, command.correlationId(), 1L, "");
        }

        @Override public String targetName() { return name; }
        @Override public void close() {}
    }
}
