/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.refdata;

import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Account;
import com.soliscode.market.api.AccountUpdate;
import com.soliscode.market.api.Firm;
import com.soliscode.market.api.FirmUpdate;
import com.soliscode.market.api.NewAccountRequest;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.RfqRole;
import com.soliscode.market.api.Session;
import com.soliscode.market.api.SessionType;
import com.soliscode.market.api.SessionUpdate;

import static org.assertj.core.api.Assertions.assertThat;

/// Unit tests for the ingress checks of [InMemoryMembershipService] (the `validate*` hooks the
/// command-log wrapper calls) and its partial-update builders: each rejection, in the order the
/// checks run, and the message it carries.
@Tag("unit")
class InMemoryMembershipServiceValidationTest {

    private static final String SENDER = "MARKET";
    private static final String TARGET = "CLIENT1";

    private final Principal operator = new Principal("admin", Set.of("VENUE_OPERATOR"), "test:operator");
    private final Principal riskAdmin = new Principal("risk", Set.of("RISK_ADMIN"), "test:risk");
    private final Principal firmAdmin = new Principal("firm-admin", Set.of("FIRM_ADMIN:1"), "test:firm");
    private final Principal otherFirmAdmin = new Principal("other", Set.of("FIRM_ADMIN:2"), "test:other");

    private InMemoryMembershipService svc;

    @BeforeEach
    void setUp() {
        svc = new InMemoryMembershipService();
        svc.applyFirmCreated(new Firm(1, "alpha", false, false, 0L, 0L), Principal.SYSTEM);
        svc.applyAccountCreated(account(10, "ACC10", false), Principal.SYSTEM);
        svc.applyAccountCreated(account(11, "ACC11", false), Principal.SYSTEM);
        svc.applySessionAdded(session(TARGET, false), Principal.SYSTEM);
    }

    private static Account account(final int id, final String name, final boolean closed) {
        return new Account(id, 1, name, closed, 100L, 200L, 300L, 400L, 500L, 600L, 700L, 0L, 0L);
    }

    private static Session session(final String target, final boolean removed) {
        return new Session(target, SENDER, 1, SessionType.ORDER_ENTRY, Set.of(1), true, removed,
                0L, 0L, RfqRole.BOTH, true);
    }

    private static AccountUpdate rename(final String name) {
        return new AccountUpdate(name, null, null, null, null, null, null, null);
    }

    // ---------------------------------------------------------------- firms

    @Test
    @DisplayName("updateFirm: missing principal, empty update, wrong firm, unknown firm, then valid")
    void validateUpdateFirm() {
        FirmUpdate rename = new FirmUpdate("beta", null);
        assertThat(svc.validateUpdateFirm(1, rename, null, "r"))
                .hasMessage("principal is required");
        assertThat(svc.validateUpdateFirm(1, rename, operator, " "))
                .hasMessage("reason is mandatory for membership mutations");
        assertThat(svc.validateUpdateFirm(1, null, operator, "r")).hasMessage("update has no fields set");
        assertThat(svc.validateUpdateFirm(1, new FirmUpdate(null, null), operator, "r"))
                .hasMessage("update has no fields set");
        assertThat(svc.validateUpdateFirm(1, rename, otherFirmAdmin, "r"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("principal lacks required role to update firm 1");
        assertThat(svc.validateUpdateFirm(7, rename, operator, "r")).hasMessage("unknown firm: 7");
        assertThat(svc.validateUpdateFirm(1, rename, firmAdmin, "r")).isNull();
    }

    // ---------------------------------------------------------------- accounts

    @Test
    @DisplayName("createAccount: wrong firm admin, duplicate id, unknown firm, name in use, then valid")
    void validateCreateAccount() {
        assertThat(svc.validateCreateAccount(NewAccountRequest.of(12, 1, "ACC12"), otherFirmAdmin, "r"))
                .hasMessage("principal lacks required role to create account 12 for firm 1");
        assertThat(svc.validateCreateAccount(NewAccountRequest.of(10, 1, "NEW"), operator, "r"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("account already exists: 10");
        assertThat(svc.validateCreateAccount(NewAccountRequest.of(12, 9, "NEW"), operator, "r"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("unknown firm: 9");
        assertThat(svc.validateCreateAccount(NewAccountRequest.of(12, 1, "ACC11"), operator, "r"))
                .hasMessage("account name already in use: ACC11 (accountId=11)");
        assertThat(svc.validateCreateAccount(NewAccountRequest.of(12, 1, "ACC12"), firmAdmin, "r")).isNull();
    }

    @Test
    @DisplayName("updateAccount: empty, unknown, closed, wrong firm, risk fields without RISK_ADMIN")
    void validateUpdateAccountRejections() {
        assertThat(svc.validateUpdateAccount(10, rename("X"), null, "r")).hasMessage("principal is required");
        assertThat(svc.validateUpdateAccount(10, null, operator, "r")).hasMessage("update has no fields set");
        assertThat(svc.validateUpdateAccount(10, new AccountUpdate(null, null, null, null, null, null, null, null),
                operator, "r")).hasMessage("update has no fields set");
        assertThat(svc.validateUpdateAccount(99, rename("X"), operator, "r")).hasMessage("unknown account: 99");

        svc.applyAccountCreated(account(13, "ACC13", true), Principal.SYSTEM);
        assertThat(svc.validateUpdateAccount(13, rename("X"), operator, "r"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("account is closed: 13");

        assertThat(svc.validateUpdateAccount(10, rename("X"), otherFirmAdmin, "r"))
                .hasMessage("principal lacks required role to update account 10");
        AccountUpdate risk = new AccountUpdate(null, 5L, null, null, null, null, null, null);
        assertThat(svc.validateUpdateAccount(10, risk, firmAdmin, "r"))
                .hasMessage("principal lacks required role to update risk fields on account 10 (requires RISK_ADMIN)");
        // A venue operator satisfies RISK_ADMIN.
        assertThat(svc.validateUpdateAccount(10, risk, operator, "r")).isNull();
    }

    @Test
    @DisplayName("updateAccount: a name another account holds is refused; its own name or a free one is not")
    void validateUpdateAccountName() {
        assertThat(svc.validateUpdateAccount(10, rename("ACC11"), firmAdmin, "r"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("account name already in use: ACC11");
        assertThat(svc.validateUpdateAccount(10, rename("ACC10"), firmAdmin, "r")).isNull();
        assertThat(svc.validateUpdateAccount(10, rename("FREE"), firmAdmin, "r")).isNull();
        Principal riskAndFirm = new Principal("both", Set.of("RISK_ADMIN", "FIRM_ADMIN:1"), "test:both");
        assertThat(svc.validateUpdateAccount(10, new AccountUpdate(null, null, null, null, null, null, 9L, null),
                riskAndFirm, "r")).isNull();
    }

    @Test
    @DisplayName("closeAccount: unknown account, wrong firm admin, then valid")
    void validateCloseAccount() {
        assertThat(svc.validateCloseAccount(10, operator, ""))
                .hasMessage("reason is mandatory for membership mutations");
        assertThat(svc.validateCloseAccount(99, operator, "r")).hasMessage("unknown account: 99");
        assertThat(svc.validateCloseAccount(10, otherFirmAdmin, "r"))
                .hasMessage("principal lacks required role to close account 10");
        assertThat(svc.validateCloseAccount(10, firmAdmin, "r")).isNull();
        assertThat(svc.validateCloseAccount(10, riskAdmin, "r"))
                .hasMessage("principal lacks required role to close account 10");
    }

    // ---------------------------------------------------------------- sessions

    @Test
    @DisplayName("updateSession: blank CompIDs, empty update, unknown, removed, wrong firm, then valid")
    void validateUpdateSession() {
        SessionUpdate cod = new SessionUpdate(null, false);
        assertThat(svc.validateUpdateSession(SENDER, TARGET, cod, null, "r")).hasMessage("principal is required");
        assertThat(svc.validateUpdateSession(null, TARGET, cod, operator, "r"))
                .hasMessage("senderCompId is required");
        assertThat(svc.validateUpdateSession(" ", TARGET, cod, operator, "r"))
                .hasMessage("senderCompId is required");
        assertThat(svc.validateUpdateSession(SENDER, null, cod, operator, "r"))
                .hasMessage("targetCompId is required");
        assertThat(svc.validateUpdateSession(SENDER, "", cod, operator, "r"))
                .hasMessage("targetCompId is required");
        assertThat(svc.validateUpdateSession(SENDER, TARGET, null, operator, "r"))
                .hasMessage("update has no fields set");
        assertThat(svc.validateUpdateSession(SENDER, TARGET, new SessionUpdate(null, null), operator, "r"))
                .hasMessage("update has no fields set");
        assertThat(svc.validateUpdateSession(SENDER, "NOPE", cod, operator, "r"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("unknown session: " + InMemoryMembershipService.sessionKey(SENDER, "NOPE"));

        svc.applySessionAdded(session("GONE", true), Principal.SYSTEM);
        assertThat(svc.validateUpdateSession(SENDER, "GONE", cod, operator, "r"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("session is removed: " + InMemoryMembershipService.sessionKey(SENDER, "GONE"));

        assertThat(svc.validateUpdateSession(SENDER, TARGET, cod, otherFirmAdmin, "r"))
                .hasMessage("principal lacks required role to update session "
                        + InMemoryMembershipService.sessionKey(SENDER, TARGET));
        assertThat(svc.validateUpdateSession(SENDER, TARGET, cod, firmAdmin, "r")).isNull();
    }

    @Test
    @DisplayName("removeSession: blank CompIDs, unknown, wrong firm, then valid")
    void validateRemoveSession() {
        assertThat(svc.validateRemoveSession(SENDER, TARGET, operator, null))
                .hasMessage("reason is mandatory for membership mutations");
        assertThat(svc.validateRemoveSession("", TARGET, operator, "r")).hasMessage("senderCompId is required");
        assertThat(svc.validateRemoveSession(SENDER, " ", operator, "r")).hasMessage("targetCompId is required");
        assertThat(svc.validateRemoveSession(SENDER, "NOPE", operator, "r"))
                .hasMessage("unknown session: " + InMemoryMembershipService.sessionKey(SENDER, "NOPE"));
        assertThat(svc.validateRemoveSession(SENDER, TARGET, otherFirmAdmin, "r"))
                .hasMessage("principal lacks required role to remove session "
                        + InMemoryMembershipService.sessionKey(SENDER, TARGET));
        assertThat(svc.validateRemoveSession(SENDER, TARGET, firmAdmin, "r")).isNull();
    }

    // ---------------------------------------------------------------- partial-update builders

    @Test
    @DisplayName("applyUpdate(Account): set fields replace, null fields keep, identity and closed kept")
    void applyAccountUpdate() {
        Account existing = account(10, "ACC10", false);

        Account all = InMemoryMembershipService.applyUpdate(existing,
                new AccountUpdate("NEW", 1L, 2L, 3L, 4L, 5L, 6L, 7L), 42L);
        assertThat(all).isEqualTo(new Account(10, 1, "NEW", false, 1L, 2L, 3L, 4L, 5L, 6L, 7L, 0L, 42L));

        Account none = InMemoryMembershipService.applyUpdate(existing,
                new AccountUpdate(null, null, null, null, null, null, null, null), 43L);
        assertThat(none).isEqualTo(new Account(10, 1, "ACC10", false, 100L, 200L, 300L, 400L, 500L, 600L, 700L,
                0L, 43L));
    }

    @Test
    @DisplayName("applyUpdate(Session): set fields replace, null fields keep, identity and removed kept")
    void applySessionUpdate() {
        Session existing = session(TARGET, false);

        Session all = InMemoryMembershipService.applyUpdate(existing,
                new SessionUpdate(Set.of(7, 8), false, RfqRole.DEALER, false), 42L);
        assertThat(all).isEqualTo(new Session(TARGET, SENDER, 1, SessionType.ORDER_ENTRY, Set.of(7, 8), false, false,
                0L, 42L, RfqRole.DEALER, false));

        Session none = InMemoryMembershipService.applyUpdate(existing,
                new SessionUpdate(null, null, null, null), 43L);
        assertThat(none).isEqualTo(new Session(TARGET, SENDER, 1, SessionType.ORDER_ENTRY, Set.of(1), true, false,
                0L, 43L, RfqRole.BOTH, true));
    }
}
