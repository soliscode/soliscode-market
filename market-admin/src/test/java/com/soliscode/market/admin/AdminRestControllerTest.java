/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin;

import java.util.Set;

import jakarta.servlet.http.HttpServletRequest;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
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
    @DisplayName("end of day routes the command with the business date as its parameter")
    void endOfDayRoutesTheCommandWithTheBusinessDateAsItsParameter() {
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
    @DisplayName("end of day with a date that cannot be read is refused and nothing is routed")
    void endOfDayWithADateThatCannotBeReadIsRefusedAndNothingIsRouted() {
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
    @DisplayName("a routed command carries the request principal and reason parameter")
    void aRoutedCommandCarriesTheRequestPrincipalAndReasonParameter() {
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
    @DisplayName("a request without a key is audited as anonymous with an empty reason")
    void aRequestWithoutAKeyIsAuditedAsAnonymousWithAnEmptyReason() {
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
    @DisplayName("halt instrument known symbol routes")
    void haltInstrumentKnownSymbolRoutes() {
        Mockito.when(instrumentResolver.resolveSymbol("AAPL")).thenReturn(1);

        ResponseEntity<?> response = controller.haltInstrument("AAPL");

        assertThat(response).isEqualTo(OK_ENTITY);
        Mockito.verify(router).route(
                Mockito.argThat(cmd -> cmd.commandType() == AdminCommandType.HALT_INSTRUMENT.wireValue()),
                Mockito.anyString());
    }

    @Test
    @DisplayName("halt instrument unknown symbol returns 404")
    void haltInstrumentUnknownSymbolReturns404() {
        Mockito.when(instrumentResolver.resolveSymbol("UNKNOWN"))
               .thenThrow(new InstrumentNotFoundException("unknown UNKNOWN"));
        Mockito.doReturn(NOT_FOUND_ENTITY).when(converter)
               .toResponseEntity(Mockito.any(), Mockito.anyString(), Mockito.any());

        ResponseEntity<?> response = controller.haltInstrument("UNKNOWN");

        assertThat(response).isEqualTo(NOT_FOUND_ENTITY);
        Mockito.verify(router, Mockito.never()).route(Mockito.any(), Mockito.anyString());
    }

    @Test
    @DisplayName("resume instrument routes")
    void resumeInstrumentRoutes() {
        Mockito.when(instrumentResolver.resolveSymbol("AAPL")).thenReturn(1);

        controller.resumeInstrument("AAPL");

        Mockito.verify(router).route(
                Mockito.argThat(cmd -> cmd.commandType() == AdminCommandType.RESUME_INSTRUMENT.wireValue()),
                Mockito.anyString());
    }

    @Test
    @DisplayName("resume instrument via auction routes")
    void resumeInstrumentViaAuctionRoutes() {
        Mockito.when(instrumentResolver.resolveSymbol("AAPL")).thenReturn(1);

        controller.resumeInstrumentViaAuction("AAPL");

        Mockito.verify(router).route(
                Mockito.argThat(cmd -> cmd.commandType() == AdminCommandType.RESUME_INSTRUMENT_AUCTION.wireValue()),
                Mockito.anyString());
    }

    @Test
    @DisplayName("suspend instrument routes")
    void suspendInstrumentRoutes() {
        Mockito.when(instrumentResolver.resolveSymbol("AAPL")).thenReturn(1);

        controller.suspendInstrument("AAPL");

        Mockito.verify(router).route(
                Mockito.argThat(cmd -> cmd.commandType() == AdminCommandType.SUSPEND_INSTRUMENT.wireValue()),
                Mockito.anyString());
    }

    @Test
    @DisplayName("unsuspend instrument routes")
    void unsuspendInstrumentRoutes() {
        Mockito.when(instrumentResolver.resolveSymbol("AAPL")).thenReturn(1);

        controller.unsuspendInstrument("AAPL");

        Mockito.verify(router).route(
                Mockito.argThat(cmd -> cmd.commandType() == AdminCommandType.UNSUSPEND_INSTRUMENT.wireValue()),
                Mockito.anyString());
    }

    @Test
    @DisplayName("trigger intraday auction routes")
    void triggerIntradayAuctionRoutes() {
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
    @DisplayName("kill switch session routes")
    void killSwitchSessionRoutes() {
        controller.killSwitchSession("CLIENT1");

        Mockito.verify(router).route(
                Mockito.argThat(cmd -> cmd.commandType() == AdminCommandType.KILL_SWITCH_SESSION.wireValue()
                        && cmd.sessionId() == CLIENT1_SESSION_ID),
                Mockito.anyString());
    }

    @Test
    @DisplayName("kill switch firm routes")
    void killSwitchFirmRoutes() {
        controller.killSwitchFirm(1);

        Mockito.verify(router).route(
                Mockito.argThat(cmd -> cmd.commandType() == AdminCommandType.KILL_SWITCH_FIRM.wireValue()
                        && cmd.firmId() == 1),
                Mockito.anyString());
    }

    @Test
    @DisplayName("kill switch account routes")
    void killSwitchAccountRoutes() {
        controller.killSwitchAccount(1);

        Mockito.verify(router).route(
                Mockito.argThat(cmd -> cmd.commandType() == AdminCommandType.KILL_SWITCH_ACCOUNT.wireValue()
                        && cmd.accountId() == 1),
                Mockito.anyString());
    }

    @Test
    @DisplayName("unblock session routes")
    void unblockSessionRoutes() {
        controller.unblockSession("CLIENT1");

        Mockito.verify(router).route(
                Mockito.argThat(cmd -> cmd.commandType() == AdminCommandType.UNBLOCK_TARGET.wireValue()
                        && cmd.parameter() == KillSwitchScope.SESSION.wireValue()
                        && cmd.sessionId() == CLIENT1_SESSION_ID),
                Mockito.anyString());
    }

    @Test
    @DisplayName("unblock firm routes")
    void unblockFirmRoutes() {
        controller.unblockFirm(42);

        Mockito.verify(router).route(
                Mockito.argThat(cmd -> cmd.commandType() == AdminCommandType.UNBLOCK_TARGET.wireValue()
                        && cmd.parameter() == KillSwitchScope.FIRM.wireValue() && cmd.firmId() == 42),
                Mockito.anyString());
    }

    @Test
    @DisplayName("unblock account routes")
    void unblockAccountRoutes() {
        controller.unblockAccount(43);

        Mockito.verify(router).route(
                Mockito.argThat(cmd -> cmd.commandType() == AdminCommandType.UNBLOCK_TARGET.wireValue()
                        && cmd.parameter() == KillSwitchScope.ACCOUNT.wireValue() && cmd.accountId() == 43),
                Mockito.anyString());
    }

    @Test
    @DisplayName("comp id endpoints unknown comp id return 404 without routing")
    void compIdEndpointsUnknownCompIdReturn404WithoutRouting() {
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
    @DisplayName("query blocked routes")
    void queryBlockedRoutes() {
        controller.queryBlocked();

        Mockito.verify(router).route(
                Mockito.argThat(cmd -> cmd.commandType() == AdminCommandType.QUERY_BLOCKED.wireValue()),
                Mockito.anyString());
    }

    // ------------------------------------------------------------------
    // Participant endpoints
    // ------------------------------------------------------------------

    @Test
    @DisplayName("suspend participant routes")
    void suspendParticipantRoutes() {
        controller.suspendParticipant("CLIENT1");

        Mockito.verify(router).route(
                Mockito.argThat(cmd -> cmd.commandType() == AdminCommandType.SUSPEND_PARTICIPANT.wireValue()
                        && cmd.sessionId() == CLIENT1_SESSION_ID),
                Mockito.anyString());
    }

    @Test
    @DisplayName("unsuspend participant routes")
    void unsuspendParticipantRoutes() {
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
    @DisplayName("query instrument state routes")
    void queryInstrumentStateRoutes() {
        Mockito.when(instrumentResolver.resolveSymbol("AAPL")).thenReturn(1);

        controller.queryInstrumentState("AAPL");

        Mockito.verify(router).route(
                Mockito.argThat(cmd -> cmd.commandType() == AdminCommandType.QUERY_INSTRUMENT_STATE.wireValue()),
                Mockito.anyString());
    }

    @Test
    @DisplayName("query instrument book routes")
    void queryInstrumentBookRoutes() {
        Mockito.when(instrumentResolver.resolveSymbol("AAPL")).thenReturn(1);

        controller.queryInstrumentBook("AAPL");

        Mockito.verify(router).route(
                Mockito.argThat(cmd -> cmd.commandType() == AdminCommandType.QUERY_INSTRUMENT_BOOK.wireValue()),
                Mockito.anyString());
    }

    @Test
    @DisplayName("query all instruments routes")
    void queryAllInstrumentsRoutes() {
        controller.queryAllInstruments();

        Mockito.verify(router).route(
                Mockito.argThat(cmd -> cmd.commandType() == AdminCommandType.QUERY_ALL_INSTRUMENTS.wireValue()),
                Mockito.anyString());
    }

    @Test
    @DisplayName("query all sessions routes")
    void queryAllSessionsRoutes() {
        controller.queryAllSessions();

        Mockito.verify(router).route(
                Mockito.argThat(cmd -> cmd.commandType() == AdminCommandType.QUERY_ALL_SESSIONS.wireValue()),
                Mockito.anyString());
    }

    @Test
    @DisplayName("query session detail routes")
    void querySessionDetailRoutes() {
        controller.querySessionDetail("CLIENT1");

        Mockito.verify(router).route(
                Mockito.argThat(cmd -> cmd.commandType() == AdminCommandType.QUERY_SESSION_DETAIL.wireValue()
                        && cmd.sessionId() == CLIENT1_SESSION_ID),
                Mockito.anyString());
    }

    @Test
    @DisplayName("query participant routes")
    void queryParticipantRoutes() {
        controller.queryParticipant("CLIENT1");

        Mockito.verify(router).route(
                Mockito.argThat(cmd -> cmd.commandType() == AdminCommandType.QUERY_PARTICIPANT.wireValue()
                        && cmd.sessionId() == CLIENT1_SESSION_ID),
                Mockito.anyString());
    }

    @Test
    @DisplayName("query system health routes")
    void querySystemHealthRoutes() {
        controller.querySystemHealth();

        Mockito.verify(router).route(
                Mockito.argThat(cmd -> cmd.commandType() == AdminCommandType.QUERY_SYSTEM_HEALTH.wireValue()),
                Mockito.anyString());
    }

    // ------------------------------------------------------------------
    // Config endpoint
    // ------------------------------------------------------------------

    @Test
    @DisplayName("update config routes")
    void updateConfigRoutes() {
        controller.updateConfig("risk.max-order-notional", 500_000L);

        Mockito.verify(router).route(
                Mockito.argThat(cmd -> cmd.commandType() == AdminCommandType.UPDATE_CONFIG.wireValue()),
                Mockito.anyString());
    }

    // ------------------------------------------------------------------
    // Breach levels (T-0587)
    // ------------------------------------------------------------------

    @Test
    @DisplayName("a breach release routes BREACH_RELEASE with the firm and the limit's wire value")
    void breachReleaseRoutesTheFirmAndTheLimit() {
        Mockito.doReturn(OK_ENTITY).when(converter).toQueryResponseEntity(Mockito.any(), Mockito.anyString());
        org.mockito.ArgumentCaptor<com.soliscode.market.api.AdminCommand> sent =
                org.mockito.ArgumentCaptor.forClass(com.soliscode.market.api.AdminCommand.class);

        controller.releaseBreachLevels(7, "firm-open-exposure");
        controller.releaseBreachLevels(8, "FIRM_RESTING_ORDERS");

        Mockito.verify(router, Mockito.times(2)).route(sent.capture(), Mockito.eq("rest@breach-release"));
        org.assertj.core.api.Assertions.assertThat(sent.getAllValues())
                .allMatch(c -> c.commandType() == AdminCommandType.BREACH_RELEASE.wireValue())
                .extracting(c -> c.firmId() + "/" + c.parameter())
                .containsExactly("7/1", "8/2");
    }

    @Test
    @DisplayName("a breach release with an unknown limit or no firm is refused and nothing is routed")
    void breachReleaseWithAnUnknownLimitIsRefused() {
        controller.releaseBreachLevels(7, "venue-resting-orders");
        controller.releaseBreachLevels(0, "firm-open-exposure");

        Mockito.verify(router, Mockito.never()).route(Mockito.any(), Mockito.anyString());
        Mockito.verify(converter, Mockito.times(2)).toResponseEntity(
                Mockito.argThat(r -> r.status()
                        == com.soliscode.market.api.AdminResponseStatus.BAD_REQUEST.wireValue()),
                Mockito.eq("breach-release"), Mockito.isNull());
        org.assertj.core.api.Assertions.assertThat(AdminRestController.breachLimit(" firm-resting-orders "))
                .isEqualTo(com.soliscode.market.api.BreachLimit.FIRM_RESTING_ORDERS);
    }
}
