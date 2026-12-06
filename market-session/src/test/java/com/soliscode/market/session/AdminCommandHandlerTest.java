/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.HashMap;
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
import com.soliscode.market.api.BreachLimit;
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
    @DisplayName("handle kill switch session blocks session returns ok")
    void handleKillSwitchSessionBlocksSessionReturnsOk() {
        AdminResponse resp = handler.handle(command(AdminCommandType.KILL_SWITCH_SESSION.wireValue(), 5, 0, 0, 1L));
        assertThat(resp.status()).isEqualTo(AdminResponseStatus.OK.wireValue());
        assertThat(killSwitchRegistry.isSessionBlocked(5)).isTrue();
    }

    @Test
    @DisplayName("handle kill switch firm blocks firm returns ok")
    void handleKillSwitchFirmBlocksFirmReturnsOk() {
        AdminResponse resp = handler.handle(command(AdminCommandType.KILL_SWITCH_FIRM.wireValue(), 0, 3, 0, 2L));
        assertThat(resp.status()).isEqualTo(AdminResponseStatus.OK.wireValue());
        assertThat(killSwitchRegistry.isFirmBlocked(3)).isTrue();
    }

    @Test
    @DisplayName("handle kill switch account blocks account returns ok")
    void handleKillSwitchAccountBlocksAccountReturnsOk() {
        AdminResponse resp = handler.handle(command(AdminCommandType.KILL_SWITCH_ACCOUNT.wireValue(), 0, 0, 7, 3L));
        assertThat(resp.status()).isEqualTo(AdminResponseStatus.OK.wireValue());
        assertThat(killSwitchRegistry.isAccountBlocked(7)).isTrue();
    }

    @Test
    @DisplayName("handle block target blocks exactly the scoped target")
    void handleBlockTargetBlocksExactlyTheScopedTarget() {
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
    @DisplayName("handle unblock target unblocks exactly the scoped target")
    void handleUnblockTargetUnblocksExactlyTheScopedTarget() {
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
    @DisplayName("handle block or unblock without scope is rejected")
    void handleBlockOrUnblockWithoutScopeIsRejected() {
        AdminResponse resp = handler.handle(command(AdminCommandType.BLOCK_TARGET.wireValue(), 9, 0, 0, 4L));
        assertThat(resp.status()).isEqualTo(AdminResponseStatus.ERROR.wireValue());
        assertThat(killSwitchRegistry.isSessionBlocked(9)).isFalse();
    }

    @Test
    @DisplayName("handle query blocked lists every blocked target")
    void handleQueryBlockedListsEveryBlockedTarget() {
        killSwitchRegistry.blockSession(12);
        killSwitchRegistry.blockSession(3);
        killSwitchRegistry.blockFirm(5);
        AdminResponse resp = handler.handle(command(AdminCommandType.QUERY_BLOCKED.wireValue(), 0, 0, 0, 8L));
        assertThat(resp.status()).isEqualTo(AdminResponseStatus.OK.wireValue());
        assertThat(resp.payload()).isEqualTo("{\"sessions\":[3, 12],\"firms\":[5],\"accounts\":[]}");
    }

    @Test
    @DisplayName("handle delegates to session admin handler for query all sessions")
    void handleDelegatesToSessionAdminHandlerForQueryAllSessions() {
        AdminResponse resp = handler.handle(command(AdminCommandType.QUERY_ALL_SESSIONS.wireValue(), 0, 0, 0, 6L));
        assertThat(resp.status()).isEqualTo(AdminResponseStatus.OK.wireValue());
    }

    @Test
    @DisplayName("every participant and query command is the session admin handler's")
    void everyParticipantAndQueryCommandIsTheSessionAdminHandlers() {
        for (final AdminCommandType type : new AdminCommandType[] {AdminCommandType.SUSPEND_PARTICIPANT,
                AdminCommandType.UNSUSPEND_PARTICIPANT, AdminCommandType.QUERY_SESSION_DETAIL,
                AdminCommandType.QUERY_PARTICIPANT, AdminCommandType.QUERY_SYSTEM_HEALTH}) {
            AdminResponse resp = handler.handle(command(type.wireValue(), 1, 1, 0, 8L));
            assertThat(resp.payload()).as(type.name()).doesNotContain("not handled by session layer");
        }
    }

    @Test
    @DisplayName("handle unknown command type returns not found")
    void handleUnknownCommandTypeReturnsNotFound() {
        AdminResponse resp = handler.handle(command(999, 0, 0, 0, 7L));
        assertThat(resp.status()).isEqualTo(AdminResponseStatus.NOT_FOUND.wireValue());
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    @Test
    @DisplayName("T-0587: BREACH_RELEASE is refused where this process neither decides nor queues releases")
    void breachReleaseIsRefusedWhereThisProcessDoesNotDecide() {
        AdminResponse resp = handler.handle(command(AdminCommandType.BREACH_RELEASE.wireValue(), 0, 7, 0, 1L,
                BreachLimit.FIRM_OPEN_EXPOSURE.wireValue()));

        assertThat(resp.status()).isEqualTo(AdminResponseStatus.INVALID_STATE.wireValue());
        assertThat(resp.payload()).isEqualTo(BreachReleases.NOT_DECIDER_TEXT);
    }

    @Test
    @DisplayName("T-0587: BREACH_RELEASE goes to the decider with its firm and limit, and answers what it did")
    void breachReleaseGoesToTheDecider() {
        int[] asked = new int[2];
        handler.setBreachReleases((firm, limit) -> {
            asked[0] = firm;
            asked[1] = limit.wireValue();
            return new BreachReleases.Outcome(true, "released \"all\"");
        });

        AdminResponse resp = handler.handle(command(AdminCommandType.BREACH_RELEASE.wireValue(), 0, 7, 0, 1L,
                BreachLimit.FIRM_RESTING_ORDERS.wireValue()));

        assertThat(resp.status()).isEqualTo(AdminResponseStatus.OK.wireValue());
        assertThat(asked).containsExactly(7, BreachLimit.FIRM_RESTING_ORDERS.wireValue());
        assertThat(resp.payload()).isEqualTo(
                "{\"firmId\":7,\"limit\":\"FIRM_RESTING_ORDERS\",\"detail\":\"released \\\"all\\\"\"}");
    }

    @Test
    @DisplayName("T-0588: a release queued for the deciding replica is accepted (202); one not queued is unavailable")
    void aQueuedReleaseIsAcceptedAndOneNotQueuedUnavailable() {
        handler.setBreachReleases((firm, limit) -> new BreachReleases.Outcome(true, "queued", true));
        AdminResponse queued = handler.handle(command(AdminCommandType.BREACH_RELEASE.wireValue(), 0, 7, 0, 1L,
                BreachLimit.FIRM_OPEN_EXPOSURE.wireValue()));
        assertThat(queued.status()).isEqualTo(AdminResponseStatus.ACCEPTED.wireValue());
        assertThat(queued.payload()).isEqualTo(
                "{\"firmId\":7,\"limit\":\"FIRM_OPEN_EXPOSURE\",\"detail\":\"queued\"}");

        handler.setBreachReleases((firm, limit) -> new BreachReleases.Outcome(false, "not queued", true));
        AdminResponse refused = handler.handle(command(AdminCommandType.BREACH_RELEASE.wireValue(), 0, 7, 0, 1L,
                BreachLimit.FIRM_OPEN_EXPOSURE.wireValue()));
        assertThat(refused.status()).isEqualTo(AdminResponseStatus.UNAVAILABLE.wireValue());
        assertThat(refused.payload()).isEqualTo("not queued");
    }

    @Test
    @DisplayName("T-0587: BREACH_RELEASE without a limit or a firm is a bad request")
    void breachReleaseWithoutALimitOrAFirmIsABadRequest() {
        handler.setBreachReleases((firm, limit) -> new BreachReleases.Outcome(true, "released"));

        assertThat(handler.handle(command(AdminCommandType.BREACH_RELEASE.wireValue(), 0, 7, 0, 1L, 9L)).status())
                .isEqualTo(AdminResponseStatus.BAD_REQUEST.wireValue());
        assertThat(handler.handle(command(AdminCommandType.BREACH_RELEASE.wireValue(), 0, 0, 0, 1L, 1L)).status())
                .isEqualTo(AdminResponseStatus.BAD_REQUEST.wireValue());
    }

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
