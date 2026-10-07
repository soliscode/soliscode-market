package com.soliscode.market.admin;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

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

    @Test
    void everyMutation_isAudited_withItsOutcome_butNotAQuery() {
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
    void should_routeHaltInstrument_toSequencer() {
        SimpleAdminCommand cmd = new SimpleAdminCommand()
            .withCommandType(AdminCommandType.HALT_INSTRUMENT.wireValue())
            .withCorrelationId(1L);
        router.route(cmd, "op");
        assertThat(sequencerTransport.lastCommand).isNotNull();
        assertThat(java.util.Objects.requireNonNull(sequencerTransport.lastCommand).commandType())
            .isEqualTo(AdminCommandType.HALT_INSTRUMENT.wireValue());
    }

    @Test
    void should_routeSuspendParticipant_toSession() {
        SimpleAdminCommand cmd = new SimpleAdminCommand()
            .withCommandType(AdminCommandType.SUSPEND_PARTICIPANT.wireValue())
            .withCorrelationId(1L);
        router.route(cmd, "op");
        assertThat(sessionTransport.lastCommand).isNotNull();
    }

    @Test
    void should_routeQueryInstrumentState_toMatching() {
        SimpleAdminCommand cmd = new SimpleAdminCommand()
            .withCommandType(AdminCommandType.QUERY_INSTRUMENT_STATE.wireValue())
            .withCorrelationId(1L);
        router.route(cmd, "op");
        assertThat(matchingTransport.lastCommand).isNotNull();
    }

    @Test
    void should_routeKillSwitch_toSessionThenSequencer() {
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
    void should_blockExactlyTheKilledTarget_withItsScope() {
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
    void should_routeUnblock_toSessionThenSequencer() {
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
    void should_notSequenceUnblock_whenSessionLayerRejectsIt() {
        sessionTransport.responseStatus = AdminResponseStatus.ERROR.wireValue();
        AdminResponse response = router.route(new SimpleAdminCommand()
            .withCommandType(AdminCommandType.UNBLOCK_TARGET.wireValue())
            .withCorrelationId(1L), "op");
        assertThat(response.status()).isEqualTo(AdminResponseStatus.ERROR.wireValue());
        assertThat(sequencerTransport.lastCommand).isNull();
    }

    @Test
    void should_returnTimeoutResponse_whenTransportTimesOut() {
        sequencerTransport.shouldTimeout = true;
        SimpleAdminCommand cmd = new SimpleAdminCommand()
            .withCommandType(AdminCommandType.HALT_INSTRUMENT.wireValue())
            .withCorrelationId(1L);
        AdminResponse response = router.route(cmd, "op");
        assertThat(response.status()).isEqualTo(AdminResponseStatus.TIMEOUT.wireValue());
    }

    @Test
    void should_returnNotFoundResponse_forUnknownCommandType() {
        SimpleAdminCommand cmd = new SimpleAdminCommand()
            .withCommandType(99)
            .withCorrelationId(1L);
        AdminResponse response = router.route(cmd, "op");
        assertThat(response.status()).isEqualTo(AdminResponseStatus.NOT_FOUND.wireValue());
    }

    @Test
    void should_routeSessionQueries_toSession() {
        for (int type : new int[]{23, 24, 25}) {
            sessionTransport.lastCommand = null;
            SimpleAdminCommand cmd = new SimpleAdminCommand()
                .withCommandType(type)
                .withCorrelationId(1L);
            router.route(cmd, "op");
            assertThat(sessionTransport.lastCommand).isNotNull();
        }
    }

    @Test
    void should_proceedWithKillSwitch_evenIfBlockTargetFails() {
        sessionTransport.responseStatus = AdminResponseStatus.ERROR.wireValue();
        SimpleAdminCommand cmd = new SimpleAdminCommand()
            .withCommandType(AdminCommandType.KILL_SWITCH_SESSION.wireValue())
            .withCorrelationId(1L);
        AdminResponse response = router.route(cmd, "op");
        // Should still reach sequencer and return its response
        assertThat(sequencerTransport.lastCommand).isNotNull();
        assertThat(response.status()).isEqualTo(AdminResponseStatus.OK.wireValue());
    }

    /// Simple stub transport that records the last command sent.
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
