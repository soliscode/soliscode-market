package com.soliscode.market.session;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.AdminCommand;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.AdminResponse;
import com.soliscode.market.api.AdminResponseStatus;
import com.soliscode.market.api.Firm;
import com.soliscode.market.api.InMemoryMembershipService;
import com.soliscode.market.api.Principal;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class SessionAdminCommandHandlerTest {

    private InMemoryMembershipService membershipService;
    private SessionRegistry sessionRegistry;
    private OrderContextStore orderContextStore;
    private KillSwitchNotifier killSwitchNotifier;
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
        killSwitchNotifier = new KillSwitchNotifier(null);
        rateLimitContexts = new HashMap<>();
        handler = new SessionAdminCommandHandler(
                membershipService, sessionRegistry, orderContextStore,
                killSwitchNotifier, rateLimitContexts);
    }

    @Test
    void handle_unknownCommandType_returnsNotFound() {
        AdminResponse resp = handler.handle(command(999, 0, 0, 42L));
        assertThat(resp.status()).isEqualTo(AdminResponseStatus.NOT_FOUND.wireValue());
        assertThat(resp.correlationId()).isEqualTo(42L);
    }

    @Test
    void handle_suspendParticipant_unknownSession_returnsNotFound() {
        AdminResponse resp = handler.handle(
                command(AdminCommandType.SUSPEND_PARTICIPANT.wireValue(), 99, 0, 1L));
        assertThat(resp.status()).isEqualTo(AdminResponseStatus.NOT_FOUND.wireValue());
    }

    @Test
    void handle_suspendParticipant_sessionWithNoFirm_returnsNotFound() {
        // sessionId=2 has firmId=0
        AdminResponse resp = handler.handle(
                command(AdminCommandType.SUSPEND_PARTICIPANT.wireValue(), 2, 0, 1L));
        assertThat(resp.status()).isEqualTo(AdminResponseStatus.NOT_FOUND.wireValue());
    }

    @Test
    void handle_suspendParticipant_knownSessionAndFirm_returnsOk() {
        AdminResponse resp = handler.handle(
                command(AdminCommandType.SUSPEND_PARTICIPANT.wireValue(), 1, 0, 5L));
        assertThat(resp.status()).isEqualTo(AdminResponseStatus.OK.wireValue());
        assertThat(resp.correlationId()).isEqualTo(5L);
    }

    @Test
    void handle_unsuspendParticipant_knownSession_returnsOk() {
        // First suspend
        membershipService.suspendFirm(10, Principal.SYSTEM, "test");
        AdminResponse resp = handler.handle(
                command(AdminCommandType.UNSUSPEND_PARTICIPANT.wireValue(), 1, 0, 6L));
        assertThat(resp.status()).isEqualTo(AdminResponseStatus.OK.wireValue());
        assertThat(resp.correlationId()).isEqualTo(6L);
    }

    @Test
    void handle_queryAllSessions_returnsOk() {
        AdminResponse resp = handler.handle(
                command(AdminCommandType.QUERY_ALL_SESSIONS.wireValue(), 0, 0, 7L));
        assertThat(resp.status()).isEqualTo(AdminResponseStatus.OK.wireValue());
        assertThat(resp.payload()).contains("sessions");
    }

    @Test
    void handle_querySessionDetail_knownSession_returnsOk() {
        AdminResponse resp = handler.handle(
                command(AdminCommandType.QUERY_SESSION_DETAIL.wireValue(), 1, 0, 8L));
        assertThat(resp.status()).isEqualTo(AdminResponseStatus.OK.wireValue());
        assertThat(resp.payload()).contains("sessionId");
        assertThat(resp.payload()).contains("openOrders");
    }

    @Test
    void handle_queryParticipant_knownSession_returnsOk() {
        AdminResponse resp = handler.handle(
                command(AdminCommandType.QUERY_PARTICIPANT.wireValue(), 1, 0, 9L));
        assertThat(resp.status()).isEqualTo(AdminResponseStatus.OK.wireValue());
        assertThat(resp.payload()).contains("firmId");
    }

    @Test
    void handle_queryParticipant_unknownSession_returnsNotFound() {
        AdminResponse resp = handler.handle(
                command(AdminCommandType.QUERY_PARTICIPANT.wireValue(), 999, 0, 10L));
        assertThat(resp.status()).isEqualTo(AdminResponseStatus.NOT_FOUND.wireValue());
    }

    @Test
    void handle_querySystemHealth_returnsOk() {
        AdminResponse resp = handler.handle(
                command(AdminCommandType.QUERY_SYSTEM_HEALTH.wireValue(), 0, 0, 11L));
        assertThat(resp.status()).isEqualTo(AdminResponseStatus.OK.wireValue());
        assertThat(resp.payload()).contains("process");
    }

    @Test
    void handle_whenExceptionThrown_returnsError() {
        // Use a membership service that throws on allFirms
        InMemoryMembershipService broken = new InMemoryMembershipService() {
            @Override public Collection<Firm> allFirms() {
                throw new RuntimeException("deliberate test failure");
            }
        };
        SessionAdminCommandHandler brokenHandler = new SessionAdminCommandHandler(
                broken, sessionRegistry, orderContextStore,
                killSwitchNotifier, rateLimitContexts);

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
