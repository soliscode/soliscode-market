/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.refdata;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Account;
import com.soliscode.market.api.AccountUpdate;
import com.soliscode.market.api.Firm;
import com.soliscode.market.api.FirmUpdate;
import com.soliscode.market.api.NewAccountRequest;
import com.soliscode.market.api.NewFirmRequest;
import com.soliscode.market.api.NewSessionRequest;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.RfqRole;
import com.soliscode.market.api.Session;
import com.soliscode.market.api.SessionProtocol;
import com.soliscode.market.api.SessionType;
import com.soliscode.market.api.SessionUpdate;

import static org.assertj.core.api.Assertions.assertThat;

/// Unit tests for [InMemoryMembershipService] covering CRUD, role gating,
/// suspension, account resolution, and listener fan-out.
@Tag("unit")
class InMemoryMembershipServiceTest {

    private final Principal operator = new Principal(
            "admin", Set.of("VENUE_OPERATOR"), "test:operator");
    private final Principal riskAdmin = new Principal(
            "risk", Set.of("RISK_ADMIN"), "test:risk");
    private final Principal firmAdmin = new Principal(
            "firm-admin", Set.of("FIRM_ADMIN:1"), "test:firm");
    private final Principal bystander = new Principal(
            "bystander", Set.of(), "test:nobody");

    @Test
    @DisplayName("T-0439: a session added at runtime may not take a reserved client CompID (a FIXP session's)")
    void reservedClientCompIdRefused() throws Exception {
        InMemoryMembershipService svc = new InMemoryMembershipService();
        svc.createFirm(new NewFirmRequest(1, "alpha", false), operator, "onboarding").get();
        svc.setReservedClientCompIds("BIN1"::equals);
        NewSessionRequest bin = new NewSessionRequest("BIN1", "OTHER", 1, SessionType.ORDER_ENTRY, Set.of(), true);
        assertThat(svc.validateAddSession(bin, operator, "add")).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("client CompID BIN1 is a FIXP session's");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> svc.addSession(bin, operator, "add").get())
                .hasMessageContaining("is a FIXP session's");
        assertThat(svc.addSession(new NewSessionRequest("FIX1", "MARKET", 1, SessionType.ORDER_ENTRY, Set.of(),
                true), operator, "add").get().targetCompId()).isEqualTo("FIX1");
    }

    @Test
    @DisplayName("T-0439: an update keeps the session's protocol, and a session added at runtime is FIX")
    void updateKeepsTheProtocol() {
        Session fixp = new Session("BIN1", "MARKET", 1, SessionType.ORDER_ENTRY, Set.of(), true, false, 1L, 1L,
                RfqRole.BOTH, true, SessionProtocol.FIXP);
        Session updated = InMemoryMembershipService.applyUpdate(fixp, new SessionUpdate(Set.of(3), false), 2L);
        assertThat(updated.protocol()).isEqualTo(SessionProtocol.FIXP);
        assertThat(updated.cancelOnDisconnect()).isFalse();
        assertThat(InMemoryMembershipService.buildSession(new NewSessionRequest("C1", "MARKET", 1,
                SessionType.ORDER_ENTRY, Set.of(), true), 3L).protocol()).isEqualTo(SessionProtocol.FIX);
    }

    @Test
    @DisplayName("T-0522: a session's gateway is one of the venue's, never changes for a client CompID, and is kept "
            + "by an update")
    void aSessionsGatewayNeverChanges() throws Exception {
        InMemoryMembershipService svc = new InMemoryMembershipService();
        svc.setGatewayCount(2);
        svc.createFirm(new NewFirmRequest(1, "alpha", false), operator, "onboarding").get();
        NewSessionRequest onTwo = new NewSessionRequest("C2", "MARKET", 1, SessionType.ORDER_ENTRY, Set.of(), true,
                RfqRole.BOTH, true, 2);
        Session added = svc.addSession(onTwo, operator, "add").get();
        assertThat(added.gateway()).isEqualTo(2);
        assertThat(InMemoryMembershipService.applyUpdate(added, new SessionUpdate(Set.of(3), false), 2L).gateway())
                .isEqualTo(2);

        assertThat(svc.validateAddSession(new NewSessionRequest("C3", "MARKET", 1, SessionType.ORDER_ENTRY,
                Set.of(), true, RfqRole.BOTH, true, 3), operator, "add"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("the venue has 2");

        svc.removeSession("MARKET", "C2", operator, "move").get();
        NewSessionRequest backOnOne = new NewSessionRequest("C2", "MARKET", 1, SessionType.ORDER_ENTRY, Set.of(),
                true, RfqRole.BOTH, true, 1);
        assertThat(svc.validateAddSession(backOnOne, operator, "add")).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("is gateway 2's (a removed session)");
        assertThat(svc.validateAddSession(onTwo, operator, "add")).as("back on its own gateway").isNull();

        InMemoryMembershipService restarted = new InMemoryMembershipService();
        restarted.setGatewayCount(2);
        restarted.createFirm(new NewFirmRequest(1, "alpha", false), operator, "onboarding").get();
        restarted.noteRemovedGateway("C2", 2); // its stored row, removed before this start
        assertThat(restarted.validateAddSession(backOnOne, operator, "add")).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("is gateway 2's");
        assertThat(new NewSessionRequest("C4", "MARKET", 1, SessionType.ORDER_ENTRY, Set.of(), true).gateway())
                .as("a request from before T-0522 is gateway 1's").isEqualTo(1);
    }

    @Test
    @DisplayName("create firm applies and fires listener")
    void createFirmAppliesAndFiresListener() throws Exception {
        InMemoryMembershipService svc = new InMemoryMembershipService();
        AtomicReference<Firm> heard = new AtomicReference<>();
        svc.onFirmCreated((firm, by) -> heard.set(firm));

        Firm result = svc.createFirm(
                new NewFirmRequest(1, "alpha", true),
                operator, "onboarding").get();

        assertThat(result.id()).isEqualTo(1);
        assertThat(result.suspended()).isFalse();
        assertThat(svc.findFirm(1)).hasValue(result);
        assertThat(heard.get()).isEqualTo(result);
    }

    @Test
    @DisplayName("create firm rejects duplicate id")
    void createFirmRejectsDuplicateId() {
        InMemoryMembershipService svc = new InMemoryMembershipService();
        svc.applyFirmCreated(
                new Firm(1, "original", false, false, 0L, 0L), Principal.SYSTEM);
        assertThat(svc.createFirm(
                new NewFirmRequest(1, "dup", false), operator, "test")
                .isCompletedExceptionally()).isTrue();
    }

    @Test
    @DisplayName("create firm rejects missing reason")
    void createFirmRejectsMissingReason() {
        InMemoryMembershipService svc = new InMemoryMembershipService();
        assertThat(svc.createFirm(
                new NewFirmRequest(1, "alpha", false), operator, "  ")
                .isCompletedExceptionally()).isTrue();
    }

    @Test
    @DisplayName("create firm rejects unauthorized principal")
    void createFirmRejectsUnauthorizedPrincipal() {
        InMemoryMembershipService svc = new InMemoryMembershipService();
        assertThat(svc.createFirm(
                new NewFirmRequest(1, "alpha", false), bystander, "test")
                .isCompletedExceptionally()).isTrue();
    }

    @Test
    @DisplayName("suspend firm requires risk admin")
    void suspendFirmRequiresRiskAdmin() throws Exception {
        InMemoryMembershipService svc = new InMemoryMembershipService();
        svc.createFirm(new NewFirmRequest(1, "alpha", false), operator, "setup").get();

        assertThat(svc.suspendFirm(1, bystander, "test")
                .isCompletedExceptionally()).isTrue();
        assertThat(svc.suspendFirm(1, firmAdmin, "test")
                .isCompletedExceptionally()).isTrue(); // FIRM_ADMIN lacks RISK_ADMIN

        svc.suspendFirm(1, riskAdmin, "compliance action").get();
        assertThat(svc.findFirm(1).orElseThrow().suspended()).isTrue();
    }

    @Test
    @DisplayName("suspend firm is idempotent")
    void suspendFirmIsIdempotent() throws Exception {
        InMemoryMembershipService svc = new InMemoryMembershipService();
        svc.createFirm(new NewFirmRequest(1, "alpha", false), operator, "setup").get();
        svc.suspendFirm(1, riskAdmin, "first").get();

        AtomicInteger count = new AtomicInteger();
        svc.onFirmSuspended((f, p, r) -> count.incrementAndGet());
        svc.suspendFirm(1, riskAdmin, "second").get();
        assertThat(count.get())
                .as("already-suspended suspendFirm is a no-op")
                .isZero();
    }

    @Test
    @DisplayName("resume firm clears suspension flag")
    void resumeFirmClearsSuspensionFlag() throws Exception {
        InMemoryMembershipService svc = new InMemoryMembershipService();
        svc.createFirm(new NewFirmRequest(1, "alpha", false), operator, "setup").get();
        svc.suspendFirm(1, riskAdmin, "suspend").get();
        assertThat(svc.findFirm(1).orElseThrow().suspended()).isTrue();

        svc.resumeFirm(1, riskAdmin, "incident resolved").get();
        assertThat(svc.findFirm(1).orElseThrow().suspended()).isFalse();
    }

    @Test
    @DisplayName("update firm partial update keeps unspecified fields")
    void updateFirmPartialUpdateKeepsUnspecifiedFields() throws Exception {
        InMemoryMembershipService svc = new InMemoryMembershipService();
        svc.createFirm(new NewFirmRequest(1, "alpha", true), operator, "setup").get();

        svc.updateFirm(1, new FirmUpdate("alpha-renamed", null),
                operator, "rename").get();

        Firm post = svc.findFirm(1).orElseThrow();
        assertThat(post.name()).isEqualTo("alpha-renamed");
        assertThat(post.smpEnabled()).isTrue(); // unchanged
    }

    @Test
    @DisplayName("update firm rejects empty update")
    void updateFirmRejectsEmptyUpdate() throws Exception {
        InMemoryMembershipService svc = new InMemoryMembershipService();
        svc.createFirm(new NewFirmRequest(1, "alpha", false), operator, "setup").get();
        assertThat(svc.updateFirm(1,
                new FirmUpdate(null, null), operator, "empty")
                .isCompletedExceptionally()).isTrue();
    }

    @Test
    @SuppressWarnings("NullAway")
    @DisplayName("create account updates both id and name index")
    void createAccountUpdatesBothIdAndNameIndex() throws Exception {
        InMemoryMembershipService svc = new InMemoryMembershipService();
        svc.createFirm(new NewFirmRequest(1, "alpha", false), operator, "setup").get();

        Account account = svc.createAccount(
                NewAccountRequest.of(10, 1, "BOOK-ALPHA"),
                operator, "onboarding").get();

        assertThat(account.id()).isEqualTo(10);
        assertThat(svc.findAccount(10)).hasValue(account);
        assertThat(svc.resolveAccountId("BOOK-ALPHA")).isEqualTo(10);
        assertThat(svc.resolveAccountId("UNKNOWN")).isZero();
        assertThat(svc.resolveAccountId(null)).isZero();
    }

    @Test
    @DisplayName("create account rejects duplicate name")
    void createAccountRejectsDuplicateName() throws Exception {
        InMemoryMembershipService svc = new InMemoryMembershipService();
        svc.createFirm(new NewFirmRequest(1, "alpha", false), operator, "setup").get();
        svc.createAccount(NewAccountRequest.of(10, 1, "BOOK"), operator, "first").get();

        assertThat(svc.createAccount(
                NewAccountRequest.of(11, 1, "BOOK"), operator, "dup")
                .isCompletedExceptionally()).isTrue();
    }

    @Test
    @DisplayName("create account rejects unknown firm")
    void createAccountRejectsUnknownFirm() {
        InMemoryMembershipService svc = new InMemoryMembershipService();
        assertThat(svc.createAccount(
                NewAccountRequest.of(10, 999, "orphan"), operator, "no firm")
                .isCompletedExceptionally()).isTrue();
    }

    @Test
    @DisplayName("update account risk fields require risk admin")
    void updateAccountRiskFieldsRequireRiskAdmin() throws Exception {
        InMemoryMembershipService svc = new InMemoryMembershipService();
        svc.createFirm(new NewFirmRequest(1, "alpha", false), operator, "setup").get();
        svc.createAccount(NewAccountRequest.of(10, 1, "BOOK"), operator, "setup").get();

        AccountUpdate riskOnly = new AccountUpdate(
                null, 5_000_000L, null, null, null, null, null, null);

        assertThat(svc.updateAccount(10, riskOnly, firmAdmin, "tighten")
                .isCompletedExceptionally())
                .as("FIRM_ADMIN cannot touch risk fields without RISK_ADMIN")
                .isTrue();

        Account updated = svc.updateAccount(10, riskOnly, operator, "tighten").get();
        assertThat(updated.maxOrderNotional()).isEqualTo(5_000_000L);
    }

    @Test
    @DisplayName("close account leaves name index for historical lookup")
    void closeAccountLeavesNameIndexForHistoricalLookup() throws Exception {
        InMemoryMembershipService svc = new InMemoryMembershipService();
        svc.createFirm(new NewFirmRequest(1, "alpha", false), operator, "setup").get();
        svc.createAccount(NewAccountRequest.of(10, 1, "BOOK"), operator, "setup").get();

        svc.closeAccount(10, operator, "eod wind-down").get();
        Account closed = svc.findAccount(10).orElseThrow();
        assertThat(closed.closed()).isTrue();
        // Name index retained so fills for historical orders still resolve
        assertThat(svc.resolveAccountId("BOOK")).isEqualTo(10);
    }

    @Test
    @DisplayName("listeners fire for each event")
    void listenersFireForEachEvent() throws Exception {
        InMemoryMembershipService svc = new InMemoryMembershipService();
        List<String> log = new CopyOnWriteArrayList<>();
        svc.onFirmCreated((f, by) -> log.add("firmCreated:" + f.id()));
        svc.onFirmSuspended((f, by, r) -> log.add("firmSuspended:" + f.id()));
        svc.onFirmResumed((f, by, r) -> log.add("firmResumed:" + f.id()));
        svc.onAccountCreated((a, by) -> log.add("accountCreated:" + a.id()));
        svc.onAccountUpdated((p, c, by) -> log.add(
                "accountUpdated:" + p.id() + "->" + c.name()));
        svc.onAccountClosed((a, by, r) -> log.add("accountClosed:" + a.id()));

        svc.createFirm(new NewFirmRequest(1, "alpha", false), operator, "setup").get();
        svc.suspendFirm(1, riskAdmin, "s").get();
        svc.resumeFirm(1, riskAdmin, "r").get();
        svc.createAccount(NewAccountRequest.of(10, 1, "BOOK"), operator, "setup").get();
        svc.updateAccount(10, new AccountUpdate(
                "BOOK-v2", null, null, null, null, null, null, null),
                operator, "rename").get();
        svc.closeAccount(10, operator, "cleanup").get();

        assertThat(log).containsExactly(
                "firmCreated:1",
                "firmSuspended:1",
                "firmResumed:1",
                "accountCreated:10",
                "accountUpdated:10->BOOK-v2",
                "accountClosed:10");
    }

    @Test
    @DisplayName("apply replayed hooks skip validation")
    void applyReplayedHooksSkipValidation() {
        // Direct apply hooks bypass role + reason checks (replay trust contract).
        InMemoryMembershipService svc = new InMemoryMembershipService();
        svc.applyFirmCreated(new Firm(1, "alpha", false, false, 0L, 0L), bystander);
        assertThat(svc.findFirm(1)).isPresent();
    }

    // ------------------------------------------------------------------
    // Session section — Feature 031 Phase 4.1
    // ------------------------------------------------------------------

    @Test
    @DisplayName("add session applies and fires listener")
    void addSessionAppliesAndFiresListener() throws Exception {
        InMemoryMembershipService svc = new InMemoryMembershipService();
        svc.createFirm(new NewFirmRequest(1, "alpha", false), operator, "setup").get();
        AtomicReference<Session> heard = new AtomicReference<>();
        svc.onSessionAdded((session, by) -> heard.set(session));

        Session session = svc.addSession(
                new NewSessionRequest("CLIENT1", "MARKET", 1,
                        SessionType.ORDER_ENTRY, Set.of(), true),
                operator, "onboarding").get();

        assertThat(session.targetCompId()).isEqualTo("CLIENT1");
        assertThat(session.removed()).isFalse();
        assertThat(svc.findSession("MARKET", "CLIENT1")).hasValue(session);
        assertThat(heard.get()).isEqualTo(session);
    }

    @Test
    @DisplayName("add session rejects unknown firm")
    void addSessionRejectsUnknownFirm() {
        InMemoryMembershipService svc = new InMemoryMembershipService();
        assertThat(svc.addSession(
                new NewSessionRequest("CLIENT1", "MARKET", 999,
                        SessionType.ORDER_ENTRY, Set.of(), false),
                operator, "bad")
                .isCompletedExceptionally()).isTrue();
    }

    @Test
    @DisplayName("add session rejects duplicate target comp id")
    void addSessionRejectsDuplicateTargetCompId() throws Exception {
        InMemoryMembershipService svc = new InMemoryMembershipService();
        svc.createFirm(new NewFirmRequest(1, "alpha", false), operator, "setup").get();
        svc.addSession(new NewSessionRequest("CLIENT1", "MARKET", 1,
                SessionType.ORDER_ENTRY, Set.of(), false), operator, "first").get();
        assertThat(svc.addSession(
                new NewSessionRequest("CLIENT1", "MARKET", 1,
                        SessionType.ORDER_ENTRY, Set.of(), false),
                operator, "dup")
                .isCompletedExceptionally()).isTrue();
    }

    @Test
    @DisplayName("add session rejects unauthorized")
    void addSessionRejectsUnauthorized() throws Exception {
        InMemoryMembershipService svc = new InMemoryMembershipService();
        svc.createFirm(new NewFirmRequest(1, "alpha", false), operator, "setup").get();
        assertThat(svc.addSession(
                new NewSessionRequest("CLIENT1", "MARKET", 1,
                        SessionType.ORDER_ENTRY, Set.of(), false),
                bystander, "nope")
                .isCompletedExceptionally()).isTrue();

        // FIRM_ADMIN of the right firm succeeds
        svc.addSession(
                new NewSessionRequest("CLIENT2", "MARKET", 1,
                        SessionType.ORDER_ENTRY, Set.of(), false),
                firmAdmin, "firm-admin ok").get();
        assertThat(svc.findSession("MARKET", "CLIENT2")).isPresent();
    }

    @Test
    @DisplayName("update session partial update preserves unchanged fields")
    void updateSessionPartialUpdatePreservesUnchangedFields() throws Exception {
        InMemoryMembershipService svc = new InMemoryMembershipService();
        svc.createFirm(new NewFirmRequest(1, "alpha", false), operator, "setup").get();
        svc.addSession(new NewSessionRequest("CLIENT1", "MARKET", 1,
                SessionType.ORDER_ENTRY, Set.of(), true), operator, "setup").get();

        svc.updateSession("MARKET", "CLIENT1", new SessionUpdate(null, false),
                operator, "disable COD").get();

        Session post = svc.findSession("MARKET", "CLIENT1").orElseThrow();
        assertThat(post.cancelOnDisconnect()).isFalse();
        assertThat(post.sessionType()).isEqualTo(SessionType.ORDER_ENTRY);
        assertThat(post.senderCompId()).isEqualTo("MARKET"); // preserved
    }

    @Test
    @DisplayName("update session rejects removed session")
    void updateSessionRejectsRemovedSession() throws Exception {
        InMemoryMembershipService svc = new InMemoryMembershipService();
        svc.createFirm(new NewFirmRequest(1, "alpha", false), operator, "setup").get();
        svc.addSession(new NewSessionRequest("CLIENT1", "MARKET", 1,
                SessionType.ORDER_ENTRY, Set.of(), false), operator, "setup").get();
        svc.removeSession("MARKET", "CLIENT1", operator, "wind-down").get();

        assertThat(svc.updateSession("MARKET", "CLIENT1",
                new SessionUpdate(null, true), operator, "reactivate")
                .isCompletedExceptionally())
                .as("cannot update removed session")
                .isTrue();
    }

    @Test
    @DisplayName("remove session soft deletes and fires listener")
    void removeSessionSoftDeletesAndFiresListener() throws Exception {
        InMemoryMembershipService svc = new InMemoryMembershipService();
        svc.createFirm(new NewFirmRequest(1, "alpha", false), operator, "setup").get();
        svc.addSession(new NewSessionRequest("CLIENT1", "MARKET", 1,
                SessionType.ORDER_ENTRY, Set.of(), false), operator, "setup").get();
        AtomicReference<Session> removed = new AtomicReference<>();
        svc.onSessionRemoved((session, by, reason) -> removed.set(session));

        svc.removeSession("MARKET", "CLIENT1", operator, "wind-down").get();
        assertThat(svc.findSession("MARKET", "CLIENT1").orElseThrow().removed()).isTrue();
        assertThat(Objects.requireNonNull(removed.get()).removed()).isTrue();
    }

    @Test
    @DisplayName("remove session is idempotent")
    void removeSessionIsIdempotent() throws Exception {
        InMemoryMembershipService svc = new InMemoryMembershipService();
        svc.createFirm(new NewFirmRequest(1, "alpha", false), operator, "setup").get();
        svc.addSession(new NewSessionRequest("CLIENT1", "MARKET", 1,
                SessionType.ORDER_ENTRY, Set.of(), false), operator, "setup").get();
        svc.removeSession("MARKET", "CLIENT1", operator, "first").get();

        AtomicInteger count = new AtomicInteger();
        svc.onSessionRemoved((s, by, r) -> count.incrementAndGet());
        svc.removeSession("MARKET", "CLIENT1", operator, "second").get();
        assertThat(count.get())
                .as("second removeSession of already-removed session is a no-op")
                .isZero();
    }

    @Test
    @DisplayName("all sessions returns removed sessions for audit")
    void allSessionsReturnsRemovedSessionsForAudit() throws Exception {
        InMemoryMembershipService svc = new InMemoryMembershipService();
        svc.createFirm(new NewFirmRequest(1, "alpha", false), operator, "setup").get();
        svc.addSession(new NewSessionRequest("CLIENT1", "MARKET", 1,
                SessionType.ORDER_ENTRY, Set.of(), false), operator, "setup").get();
        svc.removeSession("MARKET", "CLIENT1", operator, "wind-down").get();

        assertThat(svc.allSessions())
                .as("removed sessions stay in the registry for audit")
                .hasSize(1);
    }
}
