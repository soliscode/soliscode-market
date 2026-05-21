package com.soliscode.market.systemtest;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyCAdminRelaySystemTest;

import static org.assertj.core.api.Assertions.assertThat;

/// Topology C port of {@code AdminRestAuthSystemTest} (Feature 021).
///
/// Extends {@link TopologyCAdminRelaySystemTest} which starts the primary
/// context with {@code WebApplicationType.SERVLET} on {@link #adminServerPort()}.
/// Uses {@link #adminUrl(String)} for the base URL.
@Tag("system")
class TopologyCAdminRestAuthSystemTest extends TopologyCAdminRelaySystemTest {

    private static final String VALID_KEY = "test-admin-secret-key";
    private final HttpClient http = HttpClient.newHttpClient();

    @Test
    void admin_unauthorizedCaller_rejected() throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(adminUrl("/admin/instruments/AAPL/halt")))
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

    @Test
    void admin_wrongKey_rejected() throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(adminUrl("/admin/instruments/AAPL/halt")))
                .POST(HttpRequest.BodyPublishers.noBody())
                .header("X-Admin-Key", "wrong-key")
                .build();

        HttpResponse<String> response = http.send(request,
                HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode())
                .as("Wrong X-Admin-Key should return 401")
                .isEqualTo(401);
    }

    @Test
    void admin_validKey_accepted() throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(adminUrl("/admin/health")))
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
