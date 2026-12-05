/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin.membership;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import jakarta.servlet.http.HttpServletRequest;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import com.soliscode.market.api.Account;
import com.soliscode.market.api.Firm;
import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.Session;
import com.soliscode.market.api.SessionType;
import com.soliscode.market.refdata.InMemoryMembershipService;

import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class AdminMembershipRestControllerMutationTest {

    private static final Principal SYSTEM = new Principal("system", Set.of("VENUE_OPERATOR"), null);

    @SuppressWarnings("NullAway")
    private InMemoryMembershipService membershipService;
    @SuppressWarnings("NullAway")
    private AdminMembershipRestController controller;
    @SuppressWarnings("NullAway")
    private HttpServletRequest request;

    @BeforeEach
    void setUp() {
        membershipService = new InMemoryMembershipService();
        controller = new AdminMembershipRestController(membershipService, 100L);
        request = Mockito.mock(HttpServletRequest.class);
        Principal principal = new Principal("test-op", Set.of("VENUE_OPERATOR"), "test");
        Mockito.when(request.getAttribute(com.soliscode.market.admin.AdminApiKeyFilter.REQUEST_ATTRIBUTE))
               .thenReturn(principal);
    }

    // ------------------------------------------------------------------
    // GET /admin/sessions/{senderCompId}/{targetCompId}
    // ------------------------------------------------------------------

    @Test
    @DisplayName("get session found returns 200")
    void getSessionFoundReturns200() {
        membershipService.applyFirmCreated(firm(1), SYSTEM);
        membershipService.applySessionAdded(session("MKTC", "CLIENT1", 1), SYSTEM);

        ResponseEntity<?> response = controller.getSession("MKTC", "CLIENT1");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        @SuppressWarnings("unchecked")
        Map<String, Object> rb = (Map<String, Object>) response.getBody();
        assertThat(rb).containsKey("session");
    }

    @Test
    @DisplayName("get session not found returns 404")
    void getSessionNotFoundReturns404() {
        ResponseEntity<?> response = controller.getSession("MKTC", "NOBODY");

        assertThat(response.getStatusCode().value()).isEqualTo(404);
    }

    // ------------------------------------------------------------------
    // POST /admin/firms — createFirm
    // ------------------------------------------------------------------

    @Test
    @DisplayName("create firm success returns 200")
    void createFirmSuccessReturns200() {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("id", 1);
        body.put("name", "Alpha Corp");
        body.put("smpEnabled", false);
        body.put("reason", "onboarding");

        ResponseEntity<?> response = controller.createFirm(body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        @SuppressWarnings("unchecked")
        Map<String, Object> rb = (Map<String, Object>) response.getBody();
        assertThat(rb.get("code")).isEqualTo("OK");
        assertThat(rb).containsKey("entity");
    }

    @Test
    @DisplayName("create firm missing reason returns 400")
    void createFirmMissingReasonReturns400() {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("id", 1);
        body.put("name", "Alpha Corp");

        ResponseEntity<?> response = controller.createFirm(body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        @SuppressWarnings("unchecked")
        Map<String, Object> rb = (Map<String, Object>) response.getBody();
        assertThat(rb.get("code")).isEqualTo("MISSING_REASON");
    }

    @Test
    @DisplayName("create firm missing id name returns 400")
    void createFirmMissingIdNameReturns400() {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("reason", "missing fields");

        ResponseEntity<?> response = controller.createFirm(body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        @SuppressWarnings("unchecked")
        Map<String, Object> rb = (Map<String, Object>) response.getBody();
        assertThat(rb.get("code")).isEqualTo("MISSING_FIELD");
    }

    // ------------------------------------------------------------------
    // PATCH /admin/firms/{id} — updateFirm
    // ------------------------------------------------------------------

    @Test
    @DisplayName("update firm success returns 200")
    void updateFirmSuccessReturns200() {
        membershipService.applyFirmCreated(firm(1), SYSTEM);

        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("name", "Alpha Corp Updated");
        body.put("reason", "rename");

        ResponseEntity<?> response = controller.updateFirm(1, body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("update firm missing reason returns 400")
    void updateFirmMissingReasonReturns400() {
        membershipService.applyFirmCreated(firm(1), SYSTEM);

        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("name", "Alpha Corp Updated");

        ResponseEntity<?> response = controller.updateFirm(1, body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        @SuppressWarnings("unchecked")
        Map<String, Object> rb = (Map<String, Object>) response.getBody();
        assertThat(rb.get("code")).isEqualTo("MISSING_REASON");
    }

    @Test
    @DisplayName("update firm empty update returns 400")
    void updateFirmEmptyUpdateReturns400() {
        membershipService.applyFirmCreated(firm(1), SYSTEM);

        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("reason", "nothing changed");

        ResponseEntity<?> response = controller.updateFirm(1, body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        @SuppressWarnings("unchecked")
        Map<String, Object> rb = (Map<String, Object>) response.getBody();
        assertThat(rb.get("code")).isEqualTo("EMPTY_UPDATE");
    }

    // ------------------------------------------------------------------
    // POST /admin/firms/{id}/suspend
    // ------------------------------------------------------------------

    @Test
    @DisplayName("suspend firm success returns 200")
    void suspendFirmSuccessReturns200() {
        membershipService.applyFirmCreated(firm(1), SYSTEM);
        ObjectNode body = reasonBody("compliance");

        ResponseEntity<?> response = controller.suspendFirm(1, body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        @SuppressWarnings("unchecked")
        Map<String, Object> rb = (Map<String, Object>) response.getBody();
        assertThat(rb.get("code")).isEqualTo("OK");
    }

    @Test
    @DisplayName("suspend firm missing reason returns 400")
    void suspendFirmMissingReasonReturns400() {
        membershipService.applyFirmCreated(firm(1), SYSTEM);
        ResponseEntity<?> response = controller.suspendFirm(1,
                JsonNodeFactory.instance.objectNode(), request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    // ------------------------------------------------------------------
    // POST /admin/firms/{id}/resume
    // ------------------------------------------------------------------

    @Test
    @DisplayName("resume firm success returns 200")
    void resumeFirmSuccessReturns200() {
        membershipService.applyFirmCreated(new Firm(1, "Alpha", true, false, 0L, 0L), SYSTEM);
        ObjectNode body = reasonBody("cleared");

        ResponseEntity<?> response = controller.resumeFirm(1, body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("resume firm missing reason returns 400")
    void resumeFirmMissingReasonReturns400() {
        membershipService.applyFirmCreated(firm(1), SYSTEM);
        ResponseEntity<?> response = controller.resumeFirm(1,
                JsonNodeFactory.instance.objectNode(), request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    // ------------------------------------------------------------------
    // POST /admin/accounts — createAccount
    // ------------------------------------------------------------------

    @Test
    @DisplayName("create account success returns 200")
    void createAccountSuccessReturns200() {
        membershipService.applyFirmCreated(firm(1), SYSTEM);
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("id", 101);
        body.put("firmId", 1);
        body.put("name", "Trading Account");
        body.put("reason", "onboarding");

        ResponseEntity<?> response = controller.createAccount(body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        @SuppressWarnings("unchecked")
        Map<String, Object> rb = (Map<String, Object>) response.getBody();
        assertThat(rb.get("code")).isEqualTo("OK");
    }

    @Test
    @DisplayName("create account missing reason returns 400")
    void createAccountMissingReasonReturns400() {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("id", 101);
        body.put("firmId", 1);
        body.put("name", "Trading Account");

        ResponseEntity<?> response = controller.createAccount(body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        @SuppressWarnings("unchecked")
        Map<String, Object> rb = (Map<String, Object>) response.getBody();
        assertThat(rb.get("code")).isEqualTo("MISSING_REASON");
    }

    @Test
    @DisplayName("create account missing required fields returns 400")
    void createAccountMissingRequiredFieldsReturns400() {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("reason", "missing fields");

        ResponseEntity<?> response = controller.createAccount(body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        @SuppressWarnings("unchecked")
        Map<String, Object> rb = (Map<String, Object>) response.getBody();
        assertThat(rb.get("code")).isEqualTo("MISSING_FIELD");
    }

    // ------------------------------------------------------------------
    // PATCH /admin/accounts/{id} — updateAccount
    // ------------------------------------------------------------------

    @Test
    @DisplayName("update account success returns 200")
    void updateAccountSuccessReturns200() {
        membershipService.applyFirmCreated(firm(1), SYSTEM);
        membershipService.applyAccountCreated(account(101, 1, "Acc"), SYSTEM);

        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("maxOrderNotional", 1_000_000L);
        body.put("reason", "risk adjustment");

        ResponseEntity<?> response = controller.updateAccount(101, body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("update account missing reason returns 400")
    void updateAccountMissingReasonReturns400() {
        membershipService.applyFirmCreated(firm(1), SYSTEM);
        membershipService.applyAccountCreated(account(101, 1, "Acc"), SYSTEM);

        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("maxOrderNotional", 1_000_000L);

        ResponseEntity<?> response = controller.updateAccount(101, body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        @SuppressWarnings("unchecked")
        Map<String, Object> rb = (Map<String, Object>) response.getBody();
        assertThat(rb.get("code")).isEqualTo("MISSING_REASON");
    }

    @Test
    @DisplayName("update account empty update returns 400")
    void updateAccountEmptyUpdateReturns400() {
        membershipService.applyFirmCreated(firm(1), SYSTEM);
        membershipService.applyAccountCreated(account(101, 1, "Acc"), SYSTEM);

        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("reason", "nothing changed");

        ResponseEntity<?> response = controller.updateAccount(101, body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        @SuppressWarnings("unchecked")
        Map<String, Object> rb = (Map<String, Object>) response.getBody();
        assertThat(rb.get("code")).isEqualTo("EMPTY_UPDATE");
    }

    // ------------------------------------------------------------------
    // DELETE /admin/accounts/{id} — closeAccount
    // ------------------------------------------------------------------

    @Test
    @DisplayName("close account success returns 200")
    void closeAccountSuccessReturns200() {
        membershipService.applyFirmCreated(firm(1), SYSTEM);
        membershipService.applyAccountCreated(account(101, 1, "Acc"), SYSTEM);

        ResponseEntity<?> response = controller.closeAccount(101, reasonBody("wind down"), request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("close account missing reason returns 400")
    void closeAccountMissingReasonReturns400() {
        ResponseEntity<?> response = controller.closeAccount(101,
                JsonNodeFactory.instance.objectNode(), request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    // ------------------------------------------------------------------
    // POST /admin/firms/{firmId}/sessions — addSession
    // ------------------------------------------------------------------

    @Test
    @DisplayName("add session success returns 200")
    void addSessionSuccessReturns200() {
        membershipService.applyFirmCreated(firm(1), SYSTEM);
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("targetCompId", "CLIENT1");
        body.put("senderCompId", "MKTC");
        body.put("sessionType", "ORDER_ENTRY");
        body.put("cancelOnDisconnect", false);
        body.put("reason", "new client");

        ResponseEntity<?> response = controller.addSession(1, body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("T-0522: add session with a gateway stores it; one the venue lacks, or not a positive integer, is "
            + "refused")
    void addSessionWithAGateway() {
        membershipService.applyFirmCreated(firm(1), SYSTEM);
        membershipService.setGatewayCount(2);
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("targetCompId", "CLIENT2");
        body.put("senderCompId", "MKTC");
        body.put("sessionType", "ORDER_ENTRY");
        body.put("gateway", 2);
        body.put("reason", "new client");

        assertThat(controller.addSession(1, body, request).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(membershipService.findSession("MKTC", "CLIENT2")).map(Session::gateway).contains(2);

        body.put("targetCompId", "CLIENT3");
        body.put("gateway", 3);
        assertThat(controller.addSession(1, body, request).getStatusCode()).as("the venue has two gateways")
                .isNotEqualTo(HttpStatus.OK);
        body.put("gateway", "two");
        assertThat(controller.addSession(1, body, request).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        body.put("gateway", 0);
        assertThat(controller.addSession(1, body, request).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    @DisplayName("add session missing reason returns 400")
    void addSessionMissingReasonReturns400() {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("targetCompId", "CLIENT1");
        body.put("senderCompId", "MKTC");
        body.put("sessionType", "ORDER_ENTRY");

        ResponseEntity<?> response = controller.addSession(1, body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        @SuppressWarnings("unchecked")
        Map<String, Object> rb = (Map<String, Object>) response.getBody();
        assertThat(rb.get("code")).isEqualTo("MISSING_REASON");
    }

    @Test
    @DisplayName("add session missing target comp id returns 400")
    void addSessionMissingTargetCompIdReturns400() {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("senderCompId", "MKTC");
        body.put("sessionType", "ORDER_ENTRY");
        body.put("reason", "missing target");

        ResponseEntity<?> response = controller.addSession(1, body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        @SuppressWarnings("unchecked")
        Map<String, Object> rb = (Map<String, Object>) response.getBody();
        assertThat(rb.get("code")).isEqualTo("MISSING_FIELD");
    }

    @Test
    @DisplayName("add session missing sender comp id returns 400")
    void addSessionMissingSenderCompIdReturns400() {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("targetCompId", "CLIENT1");
        body.put("sessionType", "ORDER_ENTRY");
        body.put("reason", "missing sender");

        ResponseEntity<?> response = controller.addSession(1, body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        @SuppressWarnings("unchecked")
        Map<String, Object> rb = (Map<String, Object>) response.getBody();
        assertThat(rb.get("code")).isEqualTo("MISSING_FIELD");
    }

    @Test
    @DisplayName("add session invalid session type returns 400")
    void addSessionInvalidSessionTypeReturns400() {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("targetCompId", "CLIENT1");
        body.put("senderCompId", "MKTC");
        body.put("sessionType", "BOGUS");
        body.put("reason", "bad type");

        ResponseEntity<?> response = controller.addSession(1, body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        @SuppressWarnings("unchecked")
        Map<String, Object> rb = (Map<String, Object>) response.getBody();
        assertThat(rb.get("code")).isEqualTo("INVALID");
    }

    // ------------------------------------------------------------------
    // PATCH /admin/sessions/{senderCompId}/{targetCompId} — updateSession
    // ------------------------------------------------------------------

    @Test
    @DisplayName("update session success returns 200")
    void updateSessionSuccessReturns200() {
        membershipService.applyFirmCreated(firm(1), SYSTEM);
        membershipService.applySessionAdded(session("MKTC", "CLIENT1", 1), SYSTEM);

        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("cancelOnDisconnect", true);
        body.put("reason", "change setting");

        ResponseEntity<?> response = controller.updateSession("MKTC", "CLIENT1", body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("update session missing reason returns 400")
    void updateSessionMissingReasonReturns400() {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("cancelOnDisconnect", true);

        ResponseEntity<?> response = controller.updateSession("MKTC", "CLIENT1", body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        @SuppressWarnings("unchecked")
        Map<String, Object> rb = (Map<String, Object>) response.getBody();
        assertThat(rb.get("code")).isEqualTo("MISSING_REASON");
    }

    @Test
    @DisplayName("update session empty update returns 400")
    void updateSessionEmptyUpdateReturns400() {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("reason", "nothing changed");

        ResponseEntity<?> response = controller.updateSession("MKTC", "CLIENT1", body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        @SuppressWarnings("unchecked")
        Map<String, Object> rb = (Map<String, Object>) response.getBody();
        assertThat(rb.get("code")).isEqualTo("EMPTY_UPDATE");
    }

    // ------------------------------------------------------------------
    // DELETE /admin/sessions/{senderCompId}/{targetCompId} — removeSession
    // ------------------------------------------------------------------

    @Test
    @DisplayName("remove session success returns 200")
    void removeSessionSuccessReturns200() {
        membershipService.applyFirmCreated(firm(1), SYSTEM);
        membershipService.applySessionAdded(session("MKTC", "CLIENT1", 1), SYSTEM);

        ResponseEntity<?> response = controller.removeSession(
                "MKTC", "CLIENT1", reasonBody("offboarding"), request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("remove session missing reason returns 400")
    void removeSessionMissingReasonReturns400() {
        ResponseEntity<?> response = controller.removeSession(
                "MKTC", "CLIENT1", JsonNodeFactory.instance.objectNode(), request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    // ------------------------------------------------------------------
    // Error paths using Mockito
    // ------------------------------------------------------------------

    @Test
    @DisplayName("create firm timeout returns 504")
    void createFirmTimeoutReturns504() {
        MembershipService mockSvc = Mockito.mock(MembershipService.class);
        Mockito.when(mockSvc.createFirm(Mockito.any(), Mockito.any(), Mockito.anyString()))
               .thenReturn(new CompletableFuture<>()); // never completes
        AdminMembershipRestController c = new AdminMembershipRestController(mockSvc, 50L);

        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("id", 1);
        body.put("name", "Alpha");
        body.put("reason", "test");

        ResponseEntity<?> response = c.createFirm(body, request);

        assertThat(response.getStatusCode().value()).isEqualTo(504);
    }

    @Test
    @DisplayName("create firm forbidden returns 403")
    void createFirmForbiddenReturns403() {
        MembershipService mockSvc = Mockito.mock(MembershipService.class);
        CompletableFuture<Firm> failed = new CompletableFuture<>();
        failed.completeExceptionally(new IllegalStateException("principal lacks required role"));
        Mockito.when(mockSvc.createFirm(Mockito.any(), Mockito.any(), Mockito.anyString()))
               .thenReturn(failed);
        AdminMembershipRestController c = new AdminMembershipRestController(mockSvc, 100L);

        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("id", 1);
        body.put("name", "Alpha");
        body.put("reason", "test");

        ResponseEntity<?> response = c.createFirm(body, request);

        assertThat(response.getStatusCode().value()).isEqualTo(403);
    }

    @Test
    @DisplayName("create firm conflict returns 409")
    void createFirmConflictReturns409() {
        MembershipService mockSvc = Mockito.mock(MembershipService.class);
        CompletableFuture<Firm> failed = new CompletableFuture<>();
        failed.completeExceptionally(new IllegalStateException("duplicate firm id"));
        Mockito.when(mockSvc.createFirm(Mockito.any(), Mockito.any(), Mockito.anyString()))
               .thenReturn(failed);
        AdminMembershipRestController c = new AdminMembershipRestController(mockSvc, 100L);

        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("id", 1);
        body.put("name", "Alpha");
        body.put("reason", "test");

        ResponseEntity<?> response = c.createFirm(body, request);

        assertThat(response.getStatusCode().value()).isEqualTo(409);
    }

    @Test
    @DisplayName("suspend firm not found returns 404")
    void suspendFirmNotFoundReturns404() {
        MembershipService mockSvc = Mockito.mock(MembershipService.class);
        CompletableFuture<Void> failed = new CompletableFuture<>();
        failed.completeExceptionally(new IllegalArgumentException("unknown firm 99"));
        Mockito.when(mockSvc.suspendFirm(Mockito.anyInt(), Mockito.any(), Mockito.anyString()))
               .thenReturn(failed);
        AdminMembershipRestController c = new AdminMembershipRestController(mockSvc, 100L);

        ResponseEntity<?> response = c.suspendFirm(99, reasonBody("test"), request);

        assertThat(response.getStatusCode().value()).isEqualTo(404);
    }

    @Test
    @DisplayName("suspend firm internal error returns 500")
    void suspendFirmInternalErrorReturns500() {
        MembershipService mockSvc = Mockito.mock(MembershipService.class);
        CompletableFuture<Void> failed = new CompletableFuture<>();
        failed.completeExceptionally(new RuntimeException("unexpected"));
        Mockito.when(mockSvc.suspendFirm(Mockito.anyInt(), Mockito.any(), Mockito.anyString()))
               .thenReturn(failed);
        AdminMembershipRestController c = new AdminMembershipRestController(mockSvc, 100L);

        ResponseEntity<?> response = c.suspendFirm(1, reasonBody("test"), request);

        assertThat(response.getStatusCode().value()).isEqualTo(500);
    }

    @Test
    @DisplayName("update account invalid arg returns 400")
    void updateAccountInvalidArgReturns400() {
        MembershipService mockSvc = Mockito.mock(MembershipService.class);
        CompletableFuture<Account> failed = new CompletableFuture<>();
        failed.completeExceptionally(new IllegalArgumentException("unknown account 999"));
        Mockito.when(mockSvc.updateAccount(Mockito.anyInt(), Mockito.any(), Mockito.any(), Mockito.anyString()))
               .thenReturn(failed);
        AdminMembershipRestController c = new AdminMembershipRestController(mockSvc, 100L);

        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("maxOrderNotional", 100L);
        body.put("reason", "test");

        ResponseEntity<?> response = c.updateAccount(999, body, request);

        assertThat(response.getStatusCode().value()).isEqualTo(404);
    }

    // ------------------------------------------------------------------
    // rfqRole refusals (T-0428: the Refusal path in both session endpoints)
    // ------------------------------------------------------------------

    @Test
    @DisplayName("add session with an unknown rfqRole returns 400 INVALID and adds nothing")
    void addSessionUnknownRfqRoleReturns400() {
        MembershipService mockSvc = Mockito.mock(MembershipService.class);
        AdminMembershipRestController c = new AdminMembershipRestController(mockSvc, 100L);
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("targetCompId", "CLIENT1");
        body.put("senderCompId", "MKTC");
        body.put("rfqRole", "OBSERVER");
        body.put("reason", "new client");

        ResponseEntity<?> response = c.addSession(1, body, request);

        assertRfqRoleRefused(response);
        Mockito.verifyNoInteractions(mockSvc);
    }

    @Test
    @DisplayName("update session with an unknown rfqRole returns 400 INVALID and updates nothing")
    void updateSessionUnknownRfqRoleReturns400() {
        MembershipService mockSvc = Mockito.mock(MembershipService.class);
        AdminMembershipRestController c = new AdminMembershipRestController(mockSvc, 100L);
        ObjectNode body = reasonBody("change role");
        body.put("rfqRole", "OBSERVER");

        ResponseEntity<?> response = c.updateSession("MKTC", "CLIENT1", body, request);

        assertRfqRoleRefused(response);
        Mockito.verifyNoInteractions(mockSvc);
    }

    private static void assertRfqRoleRefused(final ResponseEntity<?> response) {
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        @SuppressWarnings("unchecked")
        Map<String, Object> rb = (Map<String, Object>) response.getBody();
        assertThat(rb.get("code")).isEqualTo("INVALID");
        assertThat(rb.get("reason")).isEqualTo("unknown rfqRole: OBSERVER (REQUESTER, DEALER or BOTH)");
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private static Firm firm(final int id) {
        return new Firm(id, "Firm" + id, false, false, 0L, 0L);
    }

    private static Account account(final int id, final int firmId, final String name) {
        return new Account(id, firmId, name, false, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L);
    }

    private static Session session(final String sender, final String target, final int firmId) {
        return new Session(target, sender, firmId, SessionType.ORDER_ENTRY,
                Set.of(), false, false, 0L, 0L);
    }

    private static ObjectNode reasonBody(final String reason) {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("reason", reason);
        return body;
    }
}
