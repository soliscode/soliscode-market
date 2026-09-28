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
import com.soliscode.market.api.KillSwitchScope;
import com.soliscode.market.api.Principal;
import com.soliscode.market.refdata.InMemoryMembershipService;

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
                new HashMap<>());

        handler = new AdminCommandHandler(
                killSwitchRegistry, sessionAdminHandler, sessionRegistry);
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
    void handle_blockTarget_blocksExactlyTheScopedTarget() {
        AdminResponse resp = handler.handle(scoped(AdminCommandType.BLOCK_TARGET, KillSwitchScope.SESSION, 9, 0, 0));
        assertThat(resp.status()).isEqualTo(AdminResponseStatus.OK.wireValue());
        assertThat(killSwitchRegistry.isSessionBlocked(9)).isTrue();

        handler.handle(scoped(AdminCommandType.BLOCK_TARGET, KillSwitchScope.FIRM, 0, 5, 0));
        handler.handle(scoped(AdminCommandType.BLOCK_TARGET, KillSwitchScope.ACCOUNT, 0, 0, 6));
        assertThat(killSwitchRegistry.isFirmBlocked(5)).isTrue();
        assertThat(killSwitchRegistry.isAccountBlocked(6)).isTrue();
        // T-0193 regression: a firm / account block must not block session 0.
        assertThat(killSwitchRegistry.isSessionBlocked(0)).isFalse();
    }

    @Test
    void handle_unblockTarget_unblocksExactlyTheScopedTarget() {
        killSwitchRegistry.blockSession(11);
        killSwitchRegistry.blockSession(12);
        killSwitchRegistry.blockFirm(5);
        killSwitchRegistry.blockFirm(8);
        killSwitchRegistry.blockAccount(6);

        AdminResponse resp = handler.handle(scoped(AdminCommandType.UNBLOCK_TARGET, KillSwitchScope.SESSION, 11, 0, 0));
        assertThat(resp.status()).isEqualTo(AdminResponseStatus.OK.wireValue());
        handler.handle(scoped(AdminCommandType.UNBLOCK_TARGET, KillSwitchScope.FIRM, 0, 5, 0));
        handler.handle(scoped(AdminCommandType.UNBLOCK_TARGET, KillSwitchScope.ACCOUNT, 0, 0, 6));

        assertThat(killSwitchRegistry.isSessionBlocked(11)).isFalse();
        assertThat(killSwitchRegistry.isFirmBlocked(5)).isFalse();
        assertThat(killSwitchRegistry.isAccountBlocked(6)).isFalse();
        assertThat(killSwitchRegistry.isSessionBlocked(12)).isTrue();
        assertThat(killSwitchRegistry.isFirmBlocked(8)).isTrue();
    }

    @Test
    void handle_blockOrUnblock_withoutScope_isRejected() {
        AdminResponse resp = handler.handle(command(AdminCommandType.BLOCK_TARGET.wireValue(), 9, 0, 0, 4L));
        assertThat(resp.status()).isEqualTo(AdminResponseStatus.ERROR.wireValue());
        assertThat(killSwitchRegistry.isSessionBlocked(9)).isFalse();
    }

    @Test
    void handle_queryBlocked_listsEveryBlockedTarget() {
        killSwitchRegistry.blockSession(12);
        killSwitchRegistry.blockSession(3);
        killSwitchRegistry.blockFirm(5);
        AdminResponse resp = handler.handle(command(AdminCommandType.QUERY_BLOCKED.wireValue(), 0, 0, 0, 8L));
        assertThat(resp.status()).isEqualTo(AdminResponseStatus.OK.wireValue());
        assertThat(resp.payload()).isEqualTo("{\"sessions\":[3, 12],\"firms\":[5],\"accounts\":[]}");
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
        return command(type, sessionId, firmId, accountId, correlationId, 0L);
    }

    private static AdminCommand scoped(final AdminCommandType type, final KillSwitchScope scope, final int sessionId,
                                       final int firmId, final int accountId) {
        return command(type.wireValue(), sessionId, firmId, accountId, 1L, scope.wireValue());
    }

    private static AdminCommand command(final int type, final int sessionId, final int firmId, final int accountId,
                                        final long correlationId, final long parameter) {
        return new AdminCommand() {
            @Override public int commandType()     { return type; }
            @Override public int sessionId()       { return sessionId; }
            @Override public int instrumentId()    { return -1; }
            @Override public int firmId()          { return firmId; }
            @Override public int accountId()       { return accountId; }
            @Override public long parameter()      { return parameter; }
            @Override public long correlationId()  { return correlationId; }
        };
    }
}
