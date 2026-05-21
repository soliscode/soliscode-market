package com.soliscode.market.session;

import java.util.HashMap;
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
class AdminCommandHandlerTest {

    private KillSwitchRegistry killSwitchRegistry;
    private SessionAdminCommandHandler sessionAdminHandler;
    private AdminCommandHandler handler;

    @BeforeEach
    void setUp() {
        killSwitchRegistry = new KillSwitchRegistry();
        InMemoryMembershipService membershipService = new InMemoryMembershipService();
        membershipService.applyFirmCreated(
                new Firm(1, "firm1", false, false, 0L, 0L), Principal.SYSTEM);

        SessionRegistry sessionRegistry = new SessionRegistry();
        sessionRegistry.register(new SessionRegistry.SessionInfo(
                "MARKET", "CLIENT1", 1, SessionRegistry.SessionType.ORDER_ENTRY,
                Set.of(), false));
        sessionRegistry.bindSessionId(1, Objects.requireNonNull(sessionRegistry.get("MARKET", "CLIENT1")));

        sessionAdminHandler = new SessionAdminCommandHandler(
                membershipService, sessionRegistry, new OrderContextStore(),
                new KillSwitchNotifier(null), new HashMap<>());

        handler = new AdminCommandHandler(
                killSwitchRegistry, new KillSwitchNotifier(null), sessionAdminHandler, sessionRegistry);
    }

    @Test
    void handle_killSwitchSession_blocksSession_returnsOk() {
        AdminResponse resp = handler.handle(command(AdminCommandType.KILL_SWITCH_SESSION.wireValue(), 5, 0, 0, 1L));
        assertThat(resp.status()).isEqualTo(AdminResponseStatus.OK.wireValue());
        assertThat(killSwitchRegistry.isSessionBlocked(5)).isTrue();
    }

    @Test
    void handle_killSwitchFirm_blocksFirm_returnsOk() {
        AdminResponse resp = handler.handle(command(AdminCommandType.KILL_SWITCH_FIRM.wireValue(), 0, 3, 0, 2L));
        assertThat(resp.status()).isEqualTo(AdminResponseStatus.OK.wireValue());
        assertThat(killSwitchRegistry.isFirmBlocked(3)).isTrue();
    }

    @Test
    void handle_killSwitchAccount_blocksAccount_returnsOk() {
        AdminResponse resp = handler.handle(command(AdminCommandType.KILL_SWITCH_ACCOUNT.wireValue(), 0, 0, 7, 3L));
        assertThat(resp.status()).isEqualTo(AdminResponseStatus.OK.wireValue());
        assertThat(killSwitchRegistry.isAccountBlocked(7)).isTrue();
    }

    @Test
    void handle_blockTarget_blocksSession() {
        AdminResponse resp = handler.handle(command(AdminCommandType.BLOCK_TARGET.wireValue(), 9, 0, 0, 4L));
        assertThat(resp.status()).isEqualTo(AdminResponseStatus.OK.wireValue());
        assertThat(killSwitchRegistry.isSessionBlocked(9)).isTrue();
    }

    @Test
    void handle_unblockTarget_unblocksSession() {
        killSwitchRegistry.blockSession(11);
        AdminResponse resp = handler.handle(command(AdminCommandType.UNBLOCK_TARGET.wireValue(), 11, 0, 0, 5L));
        assertThat(resp.status()).isEqualTo(AdminResponseStatus.OK.wireValue());
        assertThat(killSwitchRegistry.isSessionBlocked(11)).isFalse();
    }

    @Test
    void handle_delegatesToSessionAdminHandler_forQueryAllSessions() {
        AdminResponse resp = handler.handle(command(AdminCommandType.QUERY_ALL_SESSIONS.wireValue(), 0, 0, 0, 6L));
        assertThat(resp.status()).isEqualTo(AdminResponseStatus.OK.wireValue());
    }

    @Test
    void handle_unknownCommandType_returnsNotFound() {
        AdminResponse resp = handler.handle(command(999, 0, 0, 0, 7L));
        assertThat(resp.status()).isEqualTo(AdminResponseStatus.NOT_FOUND.wireValue());
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private static AdminCommand command(final int type, final int sessionId, final int firmId, final int accountId,
                                        final long correlationId) {
        return new AdminCommand() {
            @Override public int commandType()     { return type; }
            @Override public int sessionId()       { return sessionId; }
            @Override public int instrumentId()    { return -1; }
            @Override public int firmId()          { return firmId; }
            @Override public int accountId()       { return accountId; }
            @Override public long parameter()      { return 0L; }
            @Override public long correlationId()  { return correlationId; }
        };
    }
}
