/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.AdminCommand;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.AdminResponse;
import com.soliscode.market.api.AdminResponseStatus;
import com.soliscode.market.api.Firm;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.Principal;
import com.soliscode.market.refdata.InMemoryMembershipService;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class SessionAdminCommandHandlerTest {

    private InMemoryMembershipService membershipService;
    private SessionRegistry sessionRegistry;
    private OrderContextStore orderContextStore;
    private Map<Integer, SessionRateLimitContext> rateLimitContexts;
    private SessionAdminCommandHandler handler;

    @BeforeEach
    void setUp() {
        membershipService = new InMemoryMembershipService();
        membershipService.applyFirmCreated(
                new Firm(10, "firm-ten", false, false, 0L, 0L),
                Principal.SYSTEM);

        sessionRegistry = new SessionRegistry();
        sessionRegistry.register(new SessionRegistry.SessionInfo(
                "MARKET", "CLIENT1", 10, SessionRegistry.SessionType.ORDER_ENTRY,
                Set.of(), false));
        sessionRegistry.bindSessionId(1, Objects.requireNonNull(sessionRegistry.get("MARKET", "CLIENT1")));
        // Session with no firm binding
        sessionRegistry.register(new SessionRegistry.SessionInfo(
                "MARKET", "INFRA", 0, SessionRegistry.SessionType.ORDER_ENTRY,
                Set.of(), false));
        sessionRegistry.bindSessionId(2, Objects.requireNonNull(sessionRegistry.get("MARKET", "INFRA")));

        orderContextStore = new OrderContextStore();
        rateLimitContexts = new HashMap<>();
        handler = new SessionAdminCommandHandler(
                membershipService, sessionRegistry, orderContextStore,
                rateLimitContexts);
    }

    @Test
    @DisplayName("handle unknown command type returns not found")
    void handleUnknownCommandTypeReturnsNotFound() {
        AdminResponse resp = handler.handle(command(999, 0, 0, 42L));
        assertThat(resp.status()).isEqualTo(AdminResponseStatus.NOT_FOUND.wireValue());
        assertThat(resp.correlationId()).isEqualTo(42L);
    }

    @Test
    @DisplayName("handle suspend participant unknown session returns not found")
    void handleSuspendParticipantUnknownSessionReturnsNotFound() {
        AdminResponse resp = handler.handle(
                command(AdminCommandType.SUSPEND_PARTICIPANT.wireValue(), 99, 0, 1L));
        assertThat(resp.status()).isEqualTo(AdminResponseStatus.NOT_FOUND.wireValue());
    }

    @Test
    @DisplayName("handle suspend participant session with no firm returns not found")
    void handleSuspendParticipantSessionWithNoFirmReturnsNotFound() {
        // sessionId=2 has firmId=0
        AdminResponse resp = handler.handle(
                command(AdminCommandType.SUSPEND_PARTICIPANT.wireValue(), 2, 0, 1L));
        assertThat(resp.status()).isEqualTo(AdminResponseStatus.NOT_FOUND.wireValue());
    }

    @Test
    @DisplayName("handle suspend participant known session and firm returns ok")
    void handleSuspendParticipantKnownSessionAndFirmReturnsOk() {
        AdminResponse resp = handler.handle(
                command(AdminCommandType.SUSPEND_PARTICIPANT.wireValue(), 1, 0, 5L));
        assertThat(resp.status()).isEqualTo(AdminResponseStatus.OK.wireValue());
        assertThat(resp.correlationId()).isEqualTo(5L);
    }

    @Test
    @DisplayName("handle unsuspend participant known session returns ok")
    void handleUnsuspendParticipantKnownSessionReturnsOk() {
        // First suspend
        membershipService.suspendFirm(10, Principal.SYSTEM, "test");
        AdminResponse resp = handler.handle(
                command(AdminCommandType.UNSUSPEND_PARTICIPANT.wireValue(), 1, 0, 6L));
        assertThat(resp.status()).isEqualTo(AdminResponseStatus.OK.wireValue());
        assertThat(resp.correlationId()).isEqualTo(6L);
    }

    @Test
    @DisplayName("handle query all sessions returns ok")
    void handleQueryAllSessionsReturnsOk() {
        AdminResponse resp = handler.handle(
                command(AdminCommandType.QUERY_ALL_SESSIONS.wireValue(), 0, 0, 7L));
        assertThat(resp.status()).isEqualTo(AdminResponseStatus.OK.wireValue());
        assertThat(resp.payload()).contains("sessions");
    }

    @Test
    @DisplayName("handle query session detail known session returns ok")
    void handleQuerySessionDetailKnownSessionReturnsOk() {
        AdminResponse resp = handler.handle(
                command(AdminCommandType.QUERY_SESSION_DETAIL.wireValue(), 1, 0, 8L));
        assertThat(resp.status()).isEqualTo(AdminResponseStatus.OK.wireValue());
        assertThat(resp.payload()).contains("sessionId");
        assertThat(resp.payload()).contains("openOrders");
    }

    @Test
    @DisplayName("T-0182: session detail counts the participant's own open orders, whatever their saved number")
    void sessionDetailCountsTheParticipantsOwnOpenOrders() {
        orderContextStore.put(order(1L, 1, "CLIENT1"));
        orderContextStore.put(order(2L, 7, "CLIENT1")); // from before a restart or a reconnect
        orderContextStore.put(order(3L, 1, "INFRA"));   // another's, saved with the number CLIENT1 has now
        orderContextStore.put(order(4L, 1, "INFRA"));
        orderContextStore.put(order(5L, 1, "INFRA"));

        AdminResponse resp = handler.handle(command(AdminCommandType.QUERY_SESSION_DETAIL.wireValue(), 1, 0, 8L));
        assertThat(resp.payload()).contains("\"openOrders\":2,");
        resp = handler.handle(command(AdminCommandType.QUERY_SESSION_DETAIL.wireValue(), 2, 0, 9L));
        assertThat(resp.payload()).contains("\"openOrders\":3,");
    }

    private static MutableOrderContext order(final long orderId, final int sessionId, final String compId) {
        return new MutableOrderContext(new OrderContext(orderId, "C-" + orderId, 1, sessionId, 0, 0, 0,
                10_000L, 100L, 0L, 0L, 0, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0), "AAPL", null, compId);
    }

    @Test
    @DisplayName("session detail shows the bucket's utilisation and the order to trade ratio")
    void sessionDetailShowsTheBucketsUtilisationAndTheOtrRatio() {
        RateLimitSettings venue = RateLimitSettings.withDefaults(true);
        venue.setSessionCapacity(10);
        venue.setSessionRefillPerSecond(0);
        OrderToTradeMonitor otr = new OrderToTradeMonitor(60);
        SessionRateLimitContext ctx = new SessionRateLimitContext("S", SessionThrottleSettings.ofVenue(venue), otr);
        ctx.tokenBucket().tryConsume(5);
        rateLimitContexts.put(1, ctx);

        otr.recordOrder();
        AdminResponse resp = handler.handle(command(AdminCommandType.QUERY_SESSION_DETAIL.wireValue(), 1, 0, 9L));
        assertThat(resp.payload()).contains("\"rateLimitUtilizationPct\":" + String.format("%.2f", 50.0))
                .contains("\"otrRatio\":\"Infinity\"");

        otr.recordOrder();
        otr.recordTrade();
        resp = handler.handle(command(AdminCommandType.QUERY_SESSION_DETAIL.wireValue(), 1, 0, 10L));
        assertThat(resp.payload()).contains("\"otrRatio\":" + String.format("%.4f", 2.0));

        rateLimitContexts.put(1, new SessionRateLimitContext("S", SessionThrottleSettings.ofVenue(venue), null));
        resp = handler.handle(command(AdminCommandType.QUERY_SESSION_DETAIL.wireValue(), 1, 0, 11L));
        assertThat(resp.payload()).as("no monitor").contains("\"otrRatio\":" + String.format("%.4f", -1.0));
    }

    @Test
    @DisplayName("handle query participant known session returns ok")
    void handleQueryParticipantKnownSessionReturnsOk() {
        AdminResponse resp = handler.handle(
                command(AdminCommandType.QUERY_PARTICIPANT.wireValue(), 1, 0, 9L));
        assertThat(resp.status()).isEqualTo(AdminResponseStatus.OK.wireValue());
        assertThat(resp.payload()).contains("firmId");
    }

    @Test
    @DisplayName("handle query participant unknown session returns not found")
    void handleQueryParticipantUnknownSessionReturnsNotFound() {
        AdminResponse resp = handler.handle(
                command(AdminCommandType.QUERY_PARTICIPANT.wireValue(), 999, 0, 10L));
        assertThat(resp.status()).isEqualTo(AdminResponseStatus.NOT_FOUND.wireValue());
    }

    @Test
    @DisplayName("handle query system health returns ok")
    void handleQuerySystemHealthReturnsOk() {
        AdminResponse resp = handler.handle(
                command(AdminCommandType.QUERY_SYSTEM_HEALTH.wireValue(), 0, 0, 11L));
        assertThat(resp.status()).isEqualTo(AdminResponseStatus.OK.wireValue());
        assertThat(resp.payload()).contains("process");
    }

    @Test
    @DisplayName("handle when exception thrown returns error")
    void handleWhenExceptionThrownReturnsError() {
        // Use a membership service that throws on allFirms
        InMemoryMembershipService broken = new InMemoryMembershipService() {
            @Override public Collection<Firm> allFirms() {
                throw new RuntimeException("deliberate test failure");
            }
        };
        SessionAdminCommandHandler brokenHandler = new SessionAdminCommandHandler(
                broken, sessionRegistry, orderContextStore,
                rateLimitContexts);

        AdminResponse resp = brokenHandler.handle(
                command(AdminCommandType.QUERY_ALL_SESSIONS.wireValue(), 0, 0, 99L));
        assertThat(resp.status()).isEqualTo(AdminResponseStatus.ERROR.wireValue());
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private static AdminCommand command(final int type, final int sessionId, final int firmId,
                                        final long correlationId) {
        return new AdminCommand() {
            @Override public int commandType()     { return type; }
            @Override public int sessionId()       { return sessionId; }
            @Override public int instrumentId()    { return -1; }
            @Override public int firmId()          { return firmId; }
            @Override public int accountId()       { return 0; }
            @Override public long parameter()      { return 0L; }
            @Override public long correlationId()  { return correlationId; }
        };
    }
}
