/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.AdminRestTopologyASystemTest;

import static org.assertj.core.api.Assertions.assertThat;

/// System tests for admin REST API authentication (Feature 021).
///
/// Uses `webEnvironment=RANDOM_PORT` so the embedded web server is
/// reachable over HTTP. The `topology-a-admin-rest` profile configures
/// `market.admin.rest.api-key=test-admin-secret-key`.
class AdminRestAuthSystemTest extends AdminRestTopologyASystemTest {

    private static final String VALID_KEY = "test-admin-secret-key";
    private final HttpClient http = HttpClient.newHttpClient();

    /// AC-AD-31: REST request without Authorization header returns HTTP 401
    /// with WWW-Authenticate header.
    @Test
    @DisplayName("admin unauthorized caller rejected")
    void adminUnauthorizedCallerRejected() throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + adminPort + "/admin/instruments/AAPL/halt"))
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();

        HttpResponse<String> response = http.send(request,
                HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode())
                .as("Missing X-Admin-Key should return 401")
                .isEqualTo(401);
        assertThat(response.headers().firstValue("WWW-Authenticate"))
                .as("401 response should include WWW-Authenticate header")
                .isPresent();
    }

    /// AC-AD-31 complement: REST request with incorrect key returns 401.
    @Test
    @DisplayName("admin wrong key rejected")
    void adminWrongKeyRejected() throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + adminPort + "/admin/instruments/AAPL/halt"))
                .POST(HttpRequest.BodyPublishers.noBody())
                .header("X-Admin-Key", "wrong-key")
                .build();

        HttpResponse<String> response = http.send(request,
                HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode())
                .as("Wrong X-Admin-Key should return 401")
                .isEqualTo(401);
    }

    /// AC-AD-33: REST request with correct key returns HTTP 200.
    @Test
    @DisplayName("admin valid key accepted")
    void adminValidKeyAccepted() throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + adminPort + "/admin/health"))
                .GET()
                .header("X-Admin-Key", VALID_KEY)
                .build();

        HttpResponse<String> response = http.send(request,
                HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode())
                .as("Valid X-Admin-Key should return 200")
                .isEqualTo(200);
    }
}
