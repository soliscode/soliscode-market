/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin.membership;

import java.util.Collection;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import com.soliscode.market.api.Account;
import com.soliscode.market.api.Firm;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.Session;
import com.soliscode.market.api.SessionType;
import com.soliscode.market.refdata.InMemoryMembershipService;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class AdminMembershipRestControllerGetTest {

    private static final Principal SYSTEM = new Principal("system", Set.of("VENUE_OPERATOR"), null);

    private InMemoryMembershipService membershipService;
    private AdminMembershipRestController controller;

    @BeforeEach
    void setUp() {
        membershipService = new InMemoryMembershipService();
        controller = new AdminMembershipRestController(membershipService, 100L);
    }

    // ------------------------------------------------------------------
    // GET /admin/firms
    // ------------------------------------------------------------------

    @Test
    @DisplayName("list firms empty returns empty list")
    void listFirmsEmptyReturnsEmptyList() {
        ResponseEntity<?> response = controller.listFirms();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) response.getBody();
        assertThat(((Collection<?>) body.get("firms"))).isEmpty();
    }

    @Test
    @DisplayName("list firms with firms returns all")
    void listFirmsWithFirmsReturnsAll() {
        Firm f1 = new Firm(1, "Alpha", false, false, 0L, 0L);
        Firm f2 = new Firm(2, "Beta", false, false, 0L, 0L);
        membershipService.applyFirmCreated(f1, SYSTEM);
        membershipService.applyFirmCreated(f2, SYSTEM);

        ResponseEntity<?> response = controller.listFirms();

        @SuppressWarnings("unchecked")
        Collection<?> firms = (Collection<?>) ((Map<?, ?>) response.getBody()).get("firms");
        assertThat(firms).hasSize(2);
    }

    // ------------------------------------------------------------------
    // GET /admin/firms/{id}
    // ------------------------------------------------------------------

    @Test
    @DisplayName("get firm existing id returns 200")
    void getFirmExistingIdReturns200() {
        membershipService.applyFirmCreated(new Firm(1, "Alpha", false, false, 0L, 0L), SYSTEM);

        ResponseEntity<?> response = controller.getFirm(1);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) response.getBody();
        assertThat(body).containsKey("firm");
    }

    @Test
    @DisplayName("get firm unknown id returns 404")
    void getFirmUnknownIdReturns404() {
        ResponseEntity<?> response = controller.getFirm(99);

        assertThat(response.getStatusCode().value()).isEqualTo(404);
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) response.getBody();
        assertThat(body.get("code")).isEqualTo("NOT_FOUND");
    }

    // ------------------------------------------------------------------
    // GET /admin/accounts
    // ------------------------------------------------------------------

    @Test
    @DisplayName("list accounts with account returns it")
    void listAccountsWithAccountReturnsIt() {
        membershipService.applyFirmCreated(new Firm(1, "Alpha", false, false, 0L, 0L), SYSTEM);
        membershipService.applyAccountCreated(account(1, 1, "Acc1"), SYSTEM);

        ResponseEntity<?> response = controller.listAccounts();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        @SuppressWarnings("unchecked")
        Collection<?> accounts = (Collection<?>) ((Map<?, ?>) response.getBody()).get("accounts");
        assertThat(accounts).hasSize(1);
    }

    // ------------------------------------------------------------------
    // GET /admin/accounts/{id}
    // ------------------------------------------------------------------

    @Test
    @DisplayName("get account existing id returns 200")
    void getAccountExistingIdReturns200() {
        membershipService.applyFirmCreated(new Firm(1, "Alpha", false, false, 0L, 0L), SYSTEM);
        membershipService.applyAccountCreated(account(1, 1, "Acc1"), SYSTEM);

        ResponseEntity<?> response = controller.getAccount(1);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) response.getBody();
        assertThat(body).containsKey("account");
    }

    @Test
    @DisplayName("get account unknown id returns 404")
    void getAccountUnknownIdReturns404() {
        ResponseEntity<?> response = controller.getAccount(99);

        assertThat(response.getStatusCode().value()).isEqualTo(404);
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) response.getBody();
        assertThat(body.get("code")).isEqualTo("NOT_FOUND");
    }

    // ------------------------------------------------------------------
    // GET /admin/sessions
    // ------------------------------------------------------------------

    @Test
    @DisplayName("list sessions with session returns it")
    void listSessionsWithSessionReturnsIt() {
        membershipService.applyFirmCreated(new Firm(1, "Alpha", false, false, 0L, 0L), SYSTEM);
        membershipService.applySessionAdded(session("MKTC", "CLIENT1", 1), SYSTEM);

        ResponseEntity<?> response = controller.listSessions();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        @SuppressWarnings("unchecked")
        Collection<?> sessions = (Collection<?>) ((Map<?, ?>) response.getBody()).get("sessions");
        assertThat(sessions).hasSize(1);
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private static Account account(final int id, final int firmId, final String name) {
        return new Account(id, firmId, name, false, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L);
    }

    private static Session session(final String sender, final String target, final int firmId) {
        return new Session(target, sender, firmId, SessionType.ORDER_ENTRY,
                Set.of(), false, false, 0L, 0L);
    }
}
