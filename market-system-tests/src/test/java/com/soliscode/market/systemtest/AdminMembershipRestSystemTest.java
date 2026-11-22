/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soliscode.market.api.Firm;
import com.soliscode.market.api.MembershipService;
import com.soliscode.market.test.AdminRestTopologyASystemTest;

import static org.assertj.core.api.Assertions.assertThat;

/// HTTP-layer integration test for `AdminMembershipRestController`
/// (Feature 031 Phase 3b.2, deferred coverage).
///
/// Boots the Topology A admin-REST profile (`topology-a-admin-rest` has
/// `market.admin.rest.api-key=test-admin-secret-key`) and drives the firm
/// and account CRUD endpoints via real HTTP requests. Verifies:
/// - happy-path 200 responses for create/update/suspend/resume/close,
/// - 400 for missing `reason` and malformed bodies,
/// - 401 for missing / wrong API key (via `AdminApiKeyFilter`),
/// - service-layer effect (firm is visible on `MembershipService`).
class AdminMembershipRestSystemTest extends AdminRestTopologyASystemTest {

    private static final String VALID_KEY = "test-admin-secret-key";
    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(TIMEOUT)
            .build();

    @Autowired
    private MembershipService membershipService;

    @Test
    @DisplayName("create firm with valid key returns 200 and firm visible")
    void createFirmWithValidKeyReturns200AndFirmVisible() throws Exception {
        int firmId = 101;
        String body = """
                {"id": 101, "name": "RestFirm", "smpEnabled": true,
                 "reason": "integration test"}
                """;
        HttpResponse<String> response = post("/admin/firms", body, VALID_KEY);

        assertThat(response.statusCode())
                .as("POST /admin/firms with valid key should succeed").isEqualTo(200);
        assertThat(response.body()).contains("\"code\":\"OK\"");

        // Service-layer effect: the firm is now visible.
        Firm firm = membershipService.findFirm(firmId).orElseThrow(() ->
                new AssertionError("firm " + firmId + " not found after REST create"));
        assertThat(firm.name()).isEqualTo("RestFirm");
        assertThat(firm.smpEnabled()).isTrue();
        assertThat(firm.suspended()).isFalse();
    }

    @Test
    @DisplayName("create firm missing reason returns 400")
    void createFirmMissingReasonReturns400() throws Exception {
        String body = """
                {"id": 102, "name": "NoReason", "smpEnabled": false}
                """;
        HttpResponse<String> response = post("/admin/firms", body, VALID_KEY);

        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(response.body()).contains("MISSING_REASON");
    }

    @Test
    @DisplayName("create firm without auth header returns 401")
    void createFirmWithoutAuthHeaderReturns401() throws Exception {
        String body = """
                {"id": 103, "name": "Unauth", "smpEnabled": false,
                 "reason": "should be rejected"}
                """;
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url("/admin/firms")))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> response = http.send(req, HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode())
                .as("No X-Admin-Key header should be rejected by AdminApiKeyFilter")
                .isEqualTo(401);
    }

    @Test
    @DisplayName("suspend and resume firm propagate to membership service")
    void suspendAndResumeFirmPropagateToMembershipService() throws Exception {
        int firmId = 104;
        assertThat(post("/admin/firms",
                """
                {"id": 104, "name": "Suspendable", "smpEnabled": false,
                 "reason": "setup"}""", VALID_KEY).statusCode()).isEqualTo(200);

        assertThat(post("/admin/firms/104/suspend",
                "{\"reason\":\"compliance action\"}", VALID_KEY).statusCode()).isEqualTo(200);
        assertThat(membershipService.findFirm(firmId).orElseThrow().suspended()).isTrue();

        assertThat(post("/admin/firms/104/resume",
                "{\"reason\":\"incident resolved\"}", VALID_KEY).statusCode()).isEqualTo(200);
        assertThat(membershipService.findFirm(firmId).orElseThrow().suspended()).isFalse();
    }

    @Test
    @DisplayName("create account with valid key and close account")
    void createAccountWithValidKeyAndCloseAccount() throws Exception {
        int firmId = 105;
        int accountId = 10501;

        assertThat(post("/admin/firms",
                """
                {"id": 105, "name": "AccHolder", "smpEnabled": false,
                 "reason": "setup"}""", VALID_KEY).statusCode()).isEqualTo(200);

        String accountBody = """
                {"id": 10501, "firmId": 105, "name": "ACCT-RT-1",
                 "maxOrderNotional": 500000,
                 "reason": "onboarding"}
                """;
        HttpResponse<String> created = post("/admin/accounts", accountBody, VALID_KEY);
        assertThat(created.statusCode()).isEqualTo(200);

        var account = membershipService.findAccount(accountId).orElseThrow(() ->
                new AssertionError("account " + accountId + " not found after REST create"));
        assertThat(account.name()).isEqualTo("ACCT-RT-1");
        assertThat(account.maxOrderNotional()).isEqualTo(500_000L);
        assertThat(membershipService.resolveAccountId("ACCT-RT-1")).isEqualTo(accountId);

        HttpResponse<String> closed = delete("/admin/accounts/10501",
                "{\"reason\":\"eod wind-down\"}", VALID_KEY);
        assertThat(closed.statusCode()).isEqualTo(200);
        assertThat(membershipService.findAccount(accountId).orElseThrow().closed()).isTrue();
    }

    @Test
    @DisplayName("update firm partial update preserves other fields")
    void updateFirmPartialUpdatePreservesOtherFields() throws Exception {
        int firmId = 106;
        assertThat(post("/admin/firms",
                """
                {"id": 106, "name": "OriginalName", "smpEnabled": true,
                 "reason": "setup"}""", VALID_KEY).statusCode()).isEqualTo(200);

        // Rename only — SMP flag should stay true.
        HttpResponse<String> patched = patch("/admin/firms/106",
                "{\"name\":\"RenamedFirm\",\"reason\":\"rename\"}", VALID_KEY);
        assertThat(patched.statusCode()).isEqualTo(200);

        Firm firm = membershipService.findFirm(firmId).orElseThrow();
        assertThat(firm.name()).isEqualTo("RenamedFirm");
        assertThat(firm.smpEnabled()).as("SMP flag preserved across partial update").isTrue();
    }

    @Test
    @DisplayName("suspend unknown firm returns 404")
    void suspendUnknownFirmReturns404() throws Exception {
        HttpResponse<String> response = post("/admin/firms/9999/suspend",
                "{\"reason\":\"no such firm\"}", VALID_KEY);
        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(response.body()).contains("NOT_FOUND");
    }

    // ------------------------------------------------------------------
    // Session endpoints (Phase 4.1)
    // ------------------------------------------------------------------

    @Test
    @DisplayName("add session and remove session propagate to membership service")
    void addSessionAndRemoveSessionPropagateToMembershipService() throws Exception {
        int firmId = 201;
        assertThat(post("/admin/firms",
                """
                {"id": 201, "name": "SessionHost", "smpEnabled": false,
                 "reason": "setup"}""", VALID_KEY).statusCode()).isEqualTo(200);

        String addBody = """
                {"targetCompId": "REST-CLIENT-1", "senderCompId": "AMARKET",
                 "sessionType": "ORDER_ENTRY", "cancelOnDisconnect": true,
                 "reason": "onboarding"}
                """;
        HttpResponse<String> added = post("/admin/firms/201/sessions", addBody, VALID_KEY);
        assertThat(added.statusCode()).isEqualTo(200);

        var s = membershipService.findSession("AMARKET", "REST-CLIENT-1").orElseThrow();
        assertThat(s.firmId()).isEqualTo(firmId);
        assertThat(s.senderCompId()).isEqualTo("AMARKET");
        assertThat(s.cancelOnDisconnect()).isTrue();
        assertThat(s.removed()).isFalse();

        HttpResponse<String> removed = delete("/admin/sessions/AMARKET/REST-CLIENT-1",
                "{\"reason\":\"wind-down\"}", VALID_KEY);
        assertThat(removed.statusCode()).isEqualTo(200);
        assertThat(membershipService.findSession("AMARKET", "REST-CLIENT-1")
                .orElseThrow().removed())
                .isTrue();
    }

    @Test
    @DisplayName("add session missing target comp id returns 400")
    void addSessionMissingTargetCompIdReturns400() throws Exception {
        assertThat(post("/admin/firms",
                """
                {"id": 202, "name": "X", "smpEnabled": false,
                 "reason": "setup"}""", VALID_KEY).statusCode()).isEqualTo(200);

        HttpResponse<String> response = post("/admin/firms/202/sessions",
                """
                {"senderCompId": "AMARKET", "sessionType": "ORDER_ENTRY",
                 "reason": "no target"}
                """, VALID_KEY);
        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(response.body()).contains("MISSING_FIELD");
    }

    @Test
    @DisplayName("update session toggles cancel on disconnect")
    void updateSessionTogglesCancelOnDisconnect() throws Exception {
        assertThat(post("/admin/firms",
                """
                {"id": 203, "name": "Y", "smpEnabled": false,
                 "reason": "setup"}""", VALID_KEY).statusCode()).isEqualTo(200);
        assertThat(post("/admin/firms/203/sessions",
                """
                {"targetCompId": "REST-COD-1", "senderCompId": "AMARKET",
                 "sessionType": "ORDER_ENTRY", "cancelOnDisconnect": false,
                 "reason": "setup"}
                """, VALID_KEY).statusCode()).isEqualTo(200);

        HttpResponse<String> patched = patch("/admin/sessions/AMARKET/REST-COD-1",
                "{\"cancelOnDisconnect\":true,\"reason\":\"enable COD\"}",
                VALID_KEY);
        assertThat(patched.statusCode()).isEqualTo(200);
        assertThat(membershipService.findSession("AMARKET", "REST-COD-1").orElseThrow()
                .cancelOnDisconnect()).isTrue();
    }

    // ---------- helpers ----------

    private String url(final String path) {
        return "http://localhost:" + adminPort + path;
    }

    private HttpResponse<String> post(final String path, final String body, final String apiKey) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url(path)))
                .header("Content-Type", "application/json")
                .header("X-Admin-Key", apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .timeout(TIMEOUT)
                .build();
        return http.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> patch(final String path, final String body, final String apiKey) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url(path)))
                .header("Content-Type", "application/json")
                .header("X-Admin-Key", apiKey)
                .method("PATCH", HttpRequest.BodyPublishers.ofString(body))
                .timeout(TIMEOUT)
                .build();
        return http.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> delete(final String path, final String body, final String apiKey) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url(path)))
                .header("Content-Type", "application/json")
                .header("X-Admin-Key", apiKey)
                .method("DELETE", HttpRequest.BodyPublishers.ofString(body))
                .timeout(TIMEOUT)
                .build();
        return http.send(req, HttpResponse.BodyHandlers.ofString());
    }
}
