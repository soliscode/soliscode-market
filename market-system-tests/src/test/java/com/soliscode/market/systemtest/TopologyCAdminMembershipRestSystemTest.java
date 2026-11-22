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
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Firm;
import com.soliscode.market.api.MembershipService;
import com.soliscode.market.test.TopologyCAdminRelaySystemTest;

import static org.assertj.core.api.Assertions.assertThat;

/// Topology C port of {@code AdminMembershipRestSystemTest} (Feature 031 Phase 3b.2).
///
/// {@code MembershipService} is retrieved from the primary context.
/// The acceptor CompID in topology-C is {@code CMARKET}.
/// Admin HTTP base URL is provided by {@link #adminUrl(String)}.
@Tag("system")
class TopologyCAdminMembershipRestSystemTest extends TopologyCAdminRelaySystemTest {

    private static final String VALID_KEY = "test-admin-secret-key";
    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(TIMEOUT)
            .build();

    private static MembershipService membershipService() {
        return primaryContext().getBean(MembershipService.class);
    }

    @Test
    @DisplayName("create firm with valid key returns 200 and firm visible")
    void createFirmWithValidKeyReturns200AndFirmVisible() throws Exception {
        int firmId = 151;
        String body = """
                {"id": 151, "name": "RestFirmC", "smpEnabled": true,
                 "reason": "integration test"}
                """;
        HttpResponse<String> response = post("/admin/firms", body, VALID_KEY);

        assertThat(response.statusCode())
                .as("POST /admin/firms with valid key should succeed").isEqualTo(200);
        assertThat(response.body()).contains("\"code\":\"OK\"");

        Firm firm = membershipService().findFirm(firmId).orElseThrow(() ->
                new AssertionError("firm " + firmId + " not found after REST create"));
        assertThat(firm.name()).isEqualTo("RestFirmC");
        assertThat(firm.smpEnabled()).isTrue();
        assertThat(firm.suspended()).isFalse();
    }

    @Test
    @DisplayName("create firm missing reason returns 400")
    void createFirmMissingReasonReturns400() throws Exception {
        String body = """
                {"id": 152, "name": "NoReason", "smpEnabled": false}
                """;
        HttpResponse<String> response = post("/admin/firms", body, VALID_KEY);

        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(response.body()).contains("MISSING_REASON");
    }

    @Test
    @DisplayName("create firm without auth header returns 401")
    void createFirmWithoutAuthHeaderReturns401() throws Exception {
        String body = """
                {"id": 153, "name": "Unauth", "smpEnabled": false,
                 "reason": "should be rejected"}
                """;
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(adminUrl("/admin/firms")))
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
        assertThat(post("/admin/firms",
                """
                {"id": 154, "name": "SuspendableC", "smpEnabled": false,
                 "reason": "setup"}""", VALID_KEY).statusCode()).isEqualTo(200);

        assertThat(post("/admin/firms/154/suspend",
                "{\"reason\":\"compliance action\"}", VALID_KEY).statusCode()).isEqualTo(200);
        assertThat(membershipService().findFirm(154).orElseThrow().suspended()).isTrue();

        assertThat(post("/admin/firms/154/resume",
                "{\"reason\":\"incident resolved\"}", VALID_KEY).statusCode()).isEqualTo(200);
        assertThat(membershipService().findFirm(154).orElseThrow().suspended()).isFalse();
    }

    @Test
    @DisplayName("create account with valid key and close account")
    void createAccountWithValidKeyAndCloseAccount() throws Exception {
        int accountId = 15501;

        assertThat(post("/admin/firms",
                """
                {"id": 155, "name": "AccHolderC", "smpEnabled": false,
                 "reason": "setup"}""", VALID_KEY).statusCode()).isEqualTo(200);

        String accountBody = """
                {"id": 15501, "firmId": 155, "name": "ACCT-C-1",
                 "maxOrderNotional": 500000,
                 "reason": "onboarding"}
                """;
        HttpResponse<String> created = post("/admin/accounts", accountBody, VALID_KEY);
        assertThat(created.statusCode()).isEqualTo(200);

        var account = membershipService().findAccount(accountId).orElseThrow(() ->
                new AssertionError("account " + accountId + " not found after REST create"));
        assertThat(account.name()).isEqualTo("ACCT-C-1");
        assertThat(account.maxOrderNotional()).isEqualTo(500_000L);
        assertThat(membershipService().resolveAccountId("ACCT-C-1")).isEqualTo(accountId);

        HttpResponse<String> closed = delete("/admin/accounts/15501",
                "{\"reason\":\"eod wind-down\"}", VALID_KEY);
        assertThat(closed.statusCode()).isEqualTo(200);
        assertThat(membershipService().findAccount(accountId).orElseThrow().closed()).isTrue();
    }

    @Test
    @DisplayName("update firm partial update preserves other fields")
    void updateFirmPartialUpdatePreservesOtherFields() throws Exception {
        int firmId = 156;
        assertThat(post("/admin/firms",
                """
                {"id": 156, "name": "OriginalNameC", "smpEnabled": true,
                 "reason": "setup"}""", VALID_KEY).statusCode()).isEqualTo(200);

        HttpResponse<String> patched = patch("/admin/firms/156",
                "{\"name\":\"RenamedFirmC\",\"reason\":\"rename\"}", VALID_KEY);
        assertThat(patched.statusCode()).isEqualTo(200);

        Firm firm = membershipService().findFirm(firmId).orElseThrow();
        assertThat(firm.name()).isEqualTo("RenamedFirmC");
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
        int firmId = 251;
        assertThat(post("/admin/firms",
                """
                {"id": 251, "name": "SessionHostC", "smpEnabled": false,
                 "reason": "setup"}""", VALID_KEY).statusCode()).isEqualTo(200);

        String addBody = """
                {"targetCompId": "REST-CCLIENT-1", "senderCompId": "CMARKET",
                 "sessionType": "ORDER_ENTRY", "cancelOnDisconnect": true,
                 "reason": "onboarding"}
                """;
        HttpResponse<String> added = post("/admin/firms/251/sessions", addBody, VALID_KEY);
        assertThat(added.statusCode()).isEqualTo(200);

        var s = membershipService().findSession("CMARKET", "REST-CCLIENT-1").orElseThrow();
        assertThat(s.firmId()).isEqualTo(firmId);
        assertThat(s.senderCompId()).isEqualTo("CMARKET");
        assertThat(s.cancelOnDisconnect()).isTrue();
        assertThat(s.removed()).isFalse();

        HttpResponse<String> removed = delete("/admin/sessions/CMARKET/REST-CCLIENT-1",
                "{\"reason\":\"wind-down\"}", VALID_KEY);
        assertThat(removed.statusCode()).isEqualTo(200);
        assertThat(membershipService().findSession("CMARKET", "REST-CCLIENT-1")
                .orElseThrow().removed())
                .isTrue();
    }

    @Test
    @DisplayName("add session missing target comp id returns 400")
    void addSessionMissingTargetCompIdReturns400() throws Exception {
        assertThat(post("/admin/firms",
                """
                {"id": 252, "name": "XC", "smpEnabled": false,
                 "reason": "setup"}""", VALID_KEY).statusCode()).isEqualTo(200);

        HttpResponse<String> response = post("/admin/firms/252/sessions",
                """
                {"senderCompId": "CMARKET", "sessionType": "ORDER_ENTRY",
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
                {"id": 253, "name": "YC", "smpEnabled": false,
                 "reason": "setup"}""", VALID_KEY).statusCode()).isEqualTo(200);
        assertThat(post("/admin/firms/253/sessions",
                """
                {"targetCompId": "REST-CCOD-1", "senderCompId": "CMARKET",
                 "sessionType": "ORDER_ENTRY", "cancelOnDisconnect": false,
                 "reason": "setup"}
                """, VALID_KEY).statusCode()).isEqualTo(200);

        HttpResponse<String> patched = patch("/admin/sessions/CMARKET/REST-CCOD-1",
                "{\"cancelOnDisconnect\":true,\"reason\":\"enable COD\"}",
                VALID_KEY);
        assertThat(patched.statusCode()).isEqualTo(200);
        assertThat(membershipService().findSession("CMARKET", "REST-CCOD-1").orElseThrow()
                .cancelOnDisconnect()).isTrue();
    }

    // ---------- helpers ----------

    private HttpResponse<String> post(final String path, final String body, final String apiKey) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(adminUrl(path)))
                .header("Content-Type", "application/json")
                .header("X-Admin-Key", apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .timeout(TIMEOUT)
                .build();
        return http.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> patch(final String path, final String body, final String apiKey) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(adminUrl(path)))
                .header("Content-Type", "application/json")
                .header("X-Admin-Key", apiKey)
                .method("PATCH", HttpRequest.BodyPublishers.ofString(body))
                .timeout(TIMEOUT)
                .build();
        return http.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> delete(final String path, final String body, final String apiKey) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(adminUrl(path)))
                .header("Content-Type", "application/json")
                .header("X-Admin-Key", apiKey)
                .method("DELETE", HttpRequest.BodyPublishers.ofString(body))
                .timeout(TIMEOUT)
                .build();
        return http.send(req, HttpResponse.BodyHandlers.ofString());
    }
}
