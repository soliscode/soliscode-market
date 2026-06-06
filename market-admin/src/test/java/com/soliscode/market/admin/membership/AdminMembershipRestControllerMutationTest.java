package com.soliscode.market.admin.membership;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import jakarta.servlet.http.HttpServletRequest;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.soliscode.market.api.Account;
import com.soliscode.market.api.Firm;
import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.Session;
import com.soliscode.market.api.SessionType;
import com.soliscode.market.refdata.InMemoryMembershipService;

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
    void getSession_found_returns200() {
        membershipService.applyFirmCreated(firm(1), SYSTEM);
        membershipService.applySessionAdded(session("MKTC", "CLIENT1", 1), SYSTEM);

        ResponseEntity<?> response = controller.getSession("MKTC", "CLIENT1");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        @SuppressWarnings("unchecked")
        Map<String, Object> rb = (Map<String, Object>) response.getBody();
        assertThat(rb).containsKey("session");
    }

    @Test
    void getSession_notFound_returns404() {
        ResponseEntity<?> response = controller.getSession("MKTC", "NOBODY");

        assertThat(response.getStatusCode().value()).isEqualTo(404);
    }

    // ------------------------------------------------------------------
    // POST /admin/firms — createFirm
    // ------------------------------------------------------------------

    @Test
    void createFirm_success_returns200() {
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
    void createFirm_missingReason_returns400() {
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
    void createFirm_missingIdName_returns400() {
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
    void updateFirm_success_returns200() {
        membershipService.applyFirmCreated(firm(1), SYSTEM);

        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("name", "Alpha Corp Updated");
        body.put("reason", "rename");

        ResponseEntity<?> response = controller.updateFirm(1, body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void updateFirm_missingReason_returns400() {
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
    void updateFirm_emptyUpdate_returns400() {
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
    void suspendFirm_success_returns200() {
        membershipService.applyFirmCreated(firm(1), SYSTEM);
        ObjectNode body = reasonBody("compliance");

        ResponseEntity<?> response = controller.suspendFirm(1, body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        @SuppressWarnings("unchecked")
        Map<String, Object> rb = (Map<String, Object>) response.getBody();
        assertThat(rb.get("code")).isEqualTo("OK");
    }

    @Test
    void suspendFirm_missingReason_returns400() {
        membershipService.applyFirmCreated(firm(1), SYSTEM);
        ResponseEntity<?> response = controller.suspendFirm(1,
                JsonNodeFactory.instance.objectNode(), request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    // ------------------------------------------------------------------
    // POST /admin/firms/{id}/resume
    // ------------------------------------------------------------------

    @Test
    void resumeFirm_success_returns200() {
        membershipService.applyFirmCreated(new Firm(1, "Alpha", true, false, 0L, 0L), SYSTEM);
        ObjectNode body = reasonBody("cleared");

        ResponseEntity<?> response = controller.resumeFirm(1, body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void resumeFirm_missingReason_returns400() {
        membershipService.applyFirmCreated(firm(1), SYSTEM);
        ResponseEntity<?> response = controller.resumeFirm(1,
                JsonNodeFactory.instance.objectNode(), request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    // ------------------------------------------------------------------
    // POST /admin/accounts — createAccount
    // ------------------------------------------------------------------

    @Test
    void createAccount_success_returns200() {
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
    void createAccount_missingReason_returns400() {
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
    void createAccount_missingRequiredFields_returns400() {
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
    void updateAccount_success_returns200() {
        membershipService.applyFirmCreated(firm(1), SYSTEM);
        membershipService.applyAccountCreated(account(101, 1, "Acc"), SYSTEM);

        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("maxOrderNotional", 1_000_000L);
        body.put("reason", "risk adjustment");

        ResponseEntity<?> response = controller.updateAccount(101, body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void updateAccount_missingReason_returns400() {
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
    void updateAccount_emptyUpdate_returns400() {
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
    void closeAccount_success_returns200() {
        membershipService.applyFirmCreated(firm(1), SYSTEM);
        membershipService.applyAccountCreated(account(101, 1, "Acc"), SYSTEM);

        ResponseEntity<?> response = controller.closeAccount(101, reasonBody("wind down"), request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void closeAccount_missingReason_returns400() {
        ResponseEntity<?> response = controller.closeAccount(101,
                JsonNodeFactory.instance.objectNode(), request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    // ------------------------------------------------------------------
    // POST /admin/firms/{firmId}/sessions — addSession
    // ------------------------------------------------------------------

    @Test
    void addSession_success_returns200() {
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
    void addSession_missingReason_returns400() {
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
    void addSession_missingTargetCompId_returns400() {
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
    void addSession_missingSenderCompId_returns400() {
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
    void addSession_invalidSessionType_returns400() {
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
    void updateSession_success_returns200() {
        membershipService.applyFirmCreated(firm(1), SYSTEM);
        membershipService.applySessionAdded(session("MKTC", "CLIENT1", 1), SYSTEM);

        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("cancelOnDisconnect", true);
        body.put("reason", "change setting");

        ResponseEntity<?> response = controller.updateSession("MKTC", "CLIENT1", body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void updateSession_missingReason_returns400() {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("cancelOnDisconnect", true);

        ResponseEntity<?> response = controller.updateSession("MKTC", "CLIENT1", body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        @SuppressWarnings("unchecked")
        Map<String, Object> rb = (Map<String, Object>) response.getBody();
        assertThat(rb.get("code")).isEqualTo("MISSING_REASON");
    }

    @Test
    void updateSession_emptyUpdate_returns400() {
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
    void removeSession_success_returns200() {
        membershipService.applyFirmCreated(firm(1), SYSTEM);
        membershipService.applySessionAdded(session("MKTC", "CLIENT1", 1), SYSTEM);

        ResponseEntity<?> response = controller.removeSession(
                "MKTC", "CLIENT1", reasonBody("offboarding"), request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void removeSession_missingReason_returns400() {
        ResponseEntity<?> response = controller.removeSession(
                "MKTC", "CLIENT1", JsonNodeFactory.instance.objectNode(), request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    // ------------------------------------------------------------------
    // Error paths using Mockito
    // ------------------------------------------------------------------

    @Test
    void createFirm_timeout_returns504() {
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
    void createFirm_forbidden_returns403() {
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
    void createFirm_conflict_returns409() {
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
    void suspendFirm_notFound_returns404() {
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
    void suspendFirm_internalError_returns500() {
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
    void updateAccount_invalidArg_returns400() {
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
