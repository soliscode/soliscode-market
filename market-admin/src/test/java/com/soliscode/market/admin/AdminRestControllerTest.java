package com.soliscode.market.admin;

import java.util.Set;

import jakarta.servlet.http.HttpServletRequest;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.ResponseEntity;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import com.soliscode.market.admin.response.AdminResponseConverter;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.KillSwitchScope;
import com.soliscode.market.api.Principal;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class AdminRestControllerTest {

    private static final ResponseEntity<?> OK_ENTITY = ResponseEntity.ok("ok");
    private static final int CLIENT1_SESSION_ID = 7;
    private static final ResponseEntity<?> NOT_FOUND_ENTITY =
            ResponseEntity.status(404).body("not found");

    @SuppressWarnings("NullAway")
    private AdminCommandRouter router;
    @SuppressWarnings("NullAway")
    private AdminInstrumentResolver instrumentResolver;
    @SuppressWarnings("NullAway")
    private AdminResponseConverter converter;
    @SuppressWarnings("NullAway")
    private AdminCorrelationIdGenerator correlationIdGenerator;
    @SuppressWarnings("NullAway")
    private AdminRestController controller;

    @BeforeEach
    void setUp() {
        router = Mockito.mock(AdminCommandRouter.class);
        instrumentResolver = Mockito.mock(AdminInstrumentResolver.class);
        converter = Mockito.mock(AdminResponseConverter.class);
        correlationIdGenerator = Mockito.mock(AdminCorrelationIdGenerator.class);
        controller = new AdminRestController(router, instrumentResolver, converter, correlationIdGenerator,
                compId -> "CLIENT1".equals(compId) ? CLIENT1_SESSION_ID : -1);

        Mockito.when(correlationIdGenerator.next()).thenReturn(1L);
        Mockito.when(router.route(Mockito.any(), Mockito.anyString()))
               .thenReturn(SimpleAdminResponse.ok(1L, 0L));
        Mockito.doReturn(OK_ENTITY).when(converter)
               .toResponseEntity(Mockito.any(), Mockito.anyString(), Mockito.any());
    }

    // ------------------------------------------------------------------
    // End of day (T-0238)
    // ------------------------------------------------------------------

    @Test
    void endOfDay_routesTheCommand_withTheBusinessDateAsItsParameter() {
        Mockito.doReturn(OK_ENTITY).when(converter).toQueryResponseEntity(Mockito.any(), Mockito.anyString());
        org.mockito.ArgumentCaptor<com.soliscode.market.api.AdminCommand> sent =
                org.mockito.ArgumentCaptor.forClass(com.soliscode.market.api.AdminCommand.class);

        controller.runEndOfDay("2026-01-05");
        controller.runEndOfDay(null);

        Mockito.verify(router, Mockito.times(2)).route(sent.capture(), Mockito.eq("rest@end-of-day"));
        org.assertj.core.api.Assertions.assertThat(sent.getAllValues())
                .allMatch(c -> c.commandType() == AdminCommandType.END_OF_DAY.wireValue())
                .extracting(com.soliscode.market.api.AdminCommand::parameter)
                .containsExactly(20260105L, 0L);
    }

    @Test
    void endOfDay_withADateThatCannotBeRead_isRefused_andNothingIsRouted() {
        org.mockito.ArgumentCaptor<com.soliscode.market.api.AdminResponse> refused =
                org.mockito.ArgumentCaptor.forClass(com.soliscode.market.api.AdminResponse.class);

        controller.runEndOfDay("05/01/2026");

        Mockito.verify(router, Mockito.never()).route(Mockito.any(), Mockito.anyString());
        Mockito.verify(converter).toResponseEntity(refused.capture(), Mockito.eq("end-of-day"), Mockito.isNull());
        org.assertj.core.api.Assertions.assertThat(refused.getValue().status())
                .isEqualTo(com.soliscode.market.api.AdminResponseStatus.BAD_REQUEST.wireValue());
        org.assertj.core.api.Assertions.assertThat(refused.getValue().payload()).contains("05/01/2026");
    }

    // ------------------------------------------------------------------
    // Instrument endpoints
    // ------------------------------------------------------------------

    @Test
    void aRoutedCommand_carriesTheRequestPrincipal_andReasonParameter() {
        HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
        Principal alice = new Principal("alice", Set.of("VENUE_OPERATOR"), "rest:10.0.0.1");
        Mockito.when(request.getAttribute(AdminApiKeyFilter.REQUEST_ATTRIBUTE)).thenReturn(alice);
        Mockito.when(request.getParameter("reason")).thenReturn("news pending");
        Mockito.when(instrumentResolver.resolveSymbol("AAPL")).thenReturn(1);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        try {
            controller.haltInstrument("AAPL");
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }

        Mockito.verify(router).route(Mockito.argThat(cmd -> alice.equals(cmd.principal())
                && "news pending".equals(cmd.reason())), Mockito.anyString());
    }

    @Test
    void aRequestWithoutAKey_isAuditedAsAnonymous_withAnEmptyReason() {
        HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        try {
            controller.killSwitchFirm(3);
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }

        Mockito.verify(router).route(Mockito.argThat(cmd -> cmd.principal() != null
                && "anonymous".equals(cmd.principal().name()) && cmd.reason().isEmpty()), Mockito.anyString());
    }

    @Test
    void haltInstrument_knownSymbol_routes() {
        Mockito.when(instrumentResolver.resolveSymbol("AAPL")).thenReturn(1);

        ResponseEntity<?> response = controller.haltInstrument("AAPL");

        assertThat(response).isEqualTo(OK_ENTITY);
        Mockito.verify(router).route(
                Mockito.argThat(cmd -> cmd.commandType() == AdminCommandType.HALT_INSTRUMENT.wireValue()),
                Mockito.anyString());
    }

    @Test
    void haltInstrument_unknownSymbol_returns404() {
        Mockito.when(instrumentResolver.resolveSymbol("UNKNOWN"))
               .thenThrow(new InstrumentNotFoundException("unknown UNKNOWN"));
        Mockito.doReturn(NOT_FOUND_ENTITY).when(converter)
               .toResponseEntity(Mockito.any(), Mockito.anyString(), Mockito.any());

        ResponseEntity<?> response = controller.haltInstrument("UNKNOWN");

        assertThat(response).isEqualTo(NOT_FOUND_ENTITY);
        Mockito.verify(router, Mockito.never()).route(Mockito.any(), Mockito.anyString());
    }

    @Test
    void resumeInstrument_routes() {
        Mockito.when(instrumentResolver.resolveSymbol("AAPL")).thenReturn(1);

        controller.resumeInstrument("AAPL");

        Mockito.verify(router).route(
                Mockito.argThat(cmd -> cmd.commandType() == AdminCommandType.RESUME_INSTRUMENT.wireValue()),
                Mockito.anyString());
    }

    @Test
    void resumeInstrumentViaAuction_routes() {
        Mockito.when(instrumentResolver.resolveSymbol("AAPL")).thenReturn(1);

        controller.resumeInstrumentViaAuction("AAPL");

        Mockito.verify(router).route(
                Mockito.argThat(cmd -> cmd.commandType() == AdminCommandType.RESUME_INSTRUMENT_AUCTION.wireValue()),
                Mockito.anyString());
    }

    @Test
    void suspendInstrument_routes() {
        Mockito.when(instrumentResolver.resolveSymbol("AAPL")).thenReturn(1);

        controller.suspendInstrument("AAPL");

        Mockito.verify(router).route(
                Mockito.argThat(cmd -> cmd.commandType() == AdminCommandType.SUSPEND_INSTRUMENT.wireValue()),
                Mockito.anyString());
    }

    @Test
    void unsuspendInstrument_routes() {
        Mockito.when(instrumentResolver.resolveSymbol("AAPL")).thenReturn(1);

        controller.unsuspendInstrument("AAPL");

        Mockito.verify(router).route(
                Mockito.argThat(cmd -> cmd.commandType() == AdminCommandType.UNSUSPEND_INSTRUMENT.wireValue()),
                Mockito.anyString());
    }

    @Test
    void triggerIntradayAuction_routes() {
        Mockito.when(instrumentResolver.resolveSymbol("AAPL")).thenReturn(1);

        controller.triggerIntradayAuction("AAPL");

        Mockito.verify(router).route(
                Mockito.argThat(cmd -> cmd.commandType() == AdminCommandType.TRIGGER_INTRADAY_AUCTION.wireValue()),
                Mockito.anyString());
    }

    // ------------------------------------------------------------------
    // Kill switch endpoints
    // ------------------------------------------------------------------

    @Test
    void killSwitchSession_routes() {
        controller.killSwitchSession("CLIENT1");

        Mockito.verify(router).route(
                Mockito.argThat(cmd -> cmd.commandType() == AdminCommandType.KILL_SWITCH_SESSION.wireValue()
                        && cmd.sessionId() == CLIENT1_SESSION_ID),
                Mockito.anyString());
    }

    @Test
    void killSwitchFirm_routes() {
        controller.killSwitchFirm(1);

        Mockito.verify(router).route(
                Mockito.argThat(cmd -> cmd.commandType() == AdminCommandType.KILL_SWITCH_FIRM.wireValue()
                        && cmd.firmId() == 1),
                Mockito.anyString());
    }

    @Test
    void killSwitchAccount_routes() {
        controller.killSwitchAccount(1);

        Mockito.verify(router).route(
                Mockito.argThat(cmd -> cmd.commandType() == AdminCommandType.KILL_SWITCH_ACCOUNT.wireValue()
                        && cmd.accountId() == 1),
                Mockito.anyString());
    }

    @Test
    void unblockSession_routes() {
        controller.unblockSession("CLIENT1");

        Mockito.verify(router).route(
                Mockito.argThat(cmd -> cmd.commandType() == AdminCommandType.UNBLOCK_TARGET.wireValue()
                        && cmd.parameter() == KillSwitchScope.SESSION.wireValue()
                        && cmd.sessionId() == CLIENT1_SESSION_ID),
                Mockito.anyString());
    }

    @Test
    void unblockFirm_routes() {
        controller.unblockFirm(42);

        Mockito.verify(router).route(
                Mockito.argThat(cmd -> cmd.commandType() == AdminCommandType.UNBLOCK_TARGET.wireValue()
                        && cmd.parameter() == KillSwitchScope.FIRM.wireValue() && cmd.firmId() == 42),
                Mockito.anyString());
    }

    @Test
    void unblockAccount_routes() {
        controller.unblockAccount(43);

        Mockito.verify(router).route(
                Mockito.argThat(cmd -> cmd.commandType() == AdminCommandType.UNBLOCK_TARGET.wireValue()
                        && cmd.parameter() == KillSwitchScope.ACCOUNT.wireValue() && cmd.accountId() == 43),
                Mockito.anyString());
    }

    @Test
    void compIdEndpoints_unknownCompId_return404_withoutRouting() {
        Mockito.doReturn(NOT_FOUND_ENTITY).when(converter)
               .toResponseEntity(Mockito.argThat(r -> r.status() != 0), Mockito.anyString(), Mockito.any());

        assertThat(controller.killSwitchSession("NOBODY")).isEqualTo(NOT_FOUND_ENTITY);
        assertThat(controller.unblockSession("NOBODY")).isEqualTo(NOT_FOUND_ENTITY);
        assertThat(controller.suspendParticipant("NOBODY")).isEqualTo(NOT_FOUND_ENTITY);
        assertThat(controller.unsuspendParticipant("NOBODY")).isEqualTo(NOT_FOUND_ENTITY);
        assertThat(controller.querySessionDetail("NOBODY")).isEqualTo(NOT_FOUND_ENTITY);
        assertThat(controller.queryParticipant("NOBODY")).isEqualTo(NOT_FOUND_ENTITY);
        Mockito.verify(router, Mockito.never()).route(Mockito.any(), Mockito.anyString());
    }

    @Test
    void queryBlocked_routes() {
        controller.queryBlocked();

        Mockito.verify(router).route(
                Mockito.argThat(cmd -> cmd.commandType() == AdminCommandType.QUERY_BLOCKED.wireValue()),
                Mockito.anyString());
    }

    // ------------------------------------------------------------------
    // Participant endpoints
    // ------------------------------------------------------------------

    @Test
    void suspendParticipant_routes() {
        controller.suspendParticipant("CLIENT1");

        Mockito.verify(router).route(
                Mockito.argThat(cmd -> cmd.commandType() == AdminCommandType.SUSPEND_PARTICIPANT.wireValue()
                        && cmd.sessionId() == CLIENT1_SESSION_ID),
                Mockito.anyString());
    }

    @Test
    void unsuspendParticipant_routes() {
        controller.unsuspendParticipant("CLIENT1");

        Mockito.verify(router).route(
                Mockito.argThat(cmd -> cmd.commandType() == AdminCommandType.UNSUSPEND_PARTICIPANT.wireValue()
                        && cmd.sessionId() == CLIENT1_SESSION_ID),
                Mockito.anyString());
    }

    // ------------------------------------------------------------------
    // Query endpoints
    // ------------------------------------------------------------------

    @Test
    void queryInstrumentState_routes() {
        Mockito.when(instrumentResolver.resolveSymbol("AAPL")).thenReturn(1);

        controller.queryInstrumentState("AAPL");

        Mockito.verify(router).route(
                Mockito.argThat(cmd -> cmd.commandType() == AdminCommandType.QUERY_INSTRUMENT_STATE.wireValue()),
                Mockito.anyString());
    }

    @Test
    void queryInstrumentBook_routes() {
        Mockito.when(instrumentResolver.resolveSymbol("AAPL")).thenReturn(1);

        controller.queryInstrumentBook("AAPL");

        Mockito.verify(router).route(
                Mockito.argThat(cmd -> cmd.commandType() == AdminCommandType.QUERY_INSTRUMENT_BOOK.wireValue()),
                Mockito.anyString());
    }

    @Test
    void queryAllInstruments_routes() {
        controller.queryAllInstruments();

        Mockito.verify(router).route(
                Mockito.argThat(cmd -> cmd.commandType() == AdminCommandType.QUERY_ALL_INSTRUMENTS.wireValue()),
                Mockito.anyString());
    }

    @Test
    void queryAllSessions_routes() {
        controller.queryAllSessions();

        Mockito.verify(router).route(
                Mockito.argThat(cmd -> cmd.commandType() == AdminCommandType.QUERY_ALL_SESSIONS.wireValue()),
                Mockito.anyString());
    }

    @Test
    void querySessionDetail_routes() {
        controller.querySessionDetail("CLIENT1");

        Mockito.verify(router).route(
                Mockito.argThat(cmd -> cmd.commandType() == AdminCommandType.QUERY_SESSION_DETAIL.wireValue()
                        && cmd.sessionId() == CLIENT1_SESSION_ID),
                Mockito.anyString());
    }

    @Test
    void queryParticipant_routes() {
        controller.queryParticipant("CLIENT1");

        Mockito.verify(router).route(
                Mockito.argThat(cmd -> cmd.commandType() == AdminCommandType.QUERY_PARTICIPANT.wireValue()
                        && cmd.sessionId() == CLIENT1_SESSION_ID),
                Mockito.anyString());
    }

    @Test
    void querySystemHealth_routes() {
        controller.querySystemHealth();

        Mockito.verify(router).route(
                Mockito.argThat(cmd -> cmd.commandType() == AdminCommandType.QUERY_SYSTEM_HEALTH.wireValue()),
                Mockito.anyString());
    }

    // ------------------------------------------------------------------
    // Config endpoint
    // ------------------------------------------------------------------

    @Test
    void updateConfig_routes() {
        controller.updateConfig("risk.max-order-notional", 500_000L);

        Mockito.verify(router).route(
                Mockito.argThat(cmd -> cmd.commandType() == AdminCommandType.UPDATE_CONFIG.wireValue()),
                Mockito.anyString());
    }
}
