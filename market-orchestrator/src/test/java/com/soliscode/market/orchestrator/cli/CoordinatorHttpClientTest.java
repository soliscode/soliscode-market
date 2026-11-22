/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.cli;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Unit tests for [CoordinatorHttpClient] against a local HTTP server standing in for the coordinator.
@Tag("unit")
class CoordinatorHttpClientTest {

    private final List<String> requests = new CopyOnWriteArrayList<>();
    private HttpServer server;
    private String base;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    @DisplayName("a base URL is required")
    void baseUrlIsRequired() {
        assertThatThrownBy(() -> new CoordinatorHttpClient(null, "t"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("baseUrl required (e.g. http://coordinator.us-east-prod:8080)");
        assertThatThrownBy(() -> new CoordinatorHttpClient(" ", "t"))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("a GET carries the bearer token, and a base URL's trailing slash and a path's missing one are mended")
    void getCarriesTheToken() {
        HttpResponse<String> resp = new CoordinatorHttpClient(base + "/", "tok").get("coordinator/v1/status");
        assertThat(resp.statusCode()).isEqualTo(200);
        assertThat(resp.body()).isEqualTo("ok GET");
        assertThat(requests).containsExactly("GET /coordinator/v1/status Bearer tok - ");
    }

    @Test
    @DisplayName("a POST sends its JSON body, an absent body sends none, and no token sends no header")
    void postSendsTheBody() {
        CoordinatorHttpClient anonymous = new CoordinatorHttpClient(base, null);
        anonymous.post("/coordinator/v1/manifests/apply", "{\"a\":1}");
        new CoordinatorHttpClient(base, "").post("/coordinator/v1/deploys/d/abort", null);
        assertThat(requests).containsExactly(
            "POST /coordinator/v1/manifests/apply null application/json {\"a\":1}",
            "POST /coordinator/v1/deploys/d/abort null application/json ");
    }

    @Test
    @DisplayName("a coordinator that cannot be reached fails with the request named")
    void unreachableCoordinator() throws IOException {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        CoordinatorHttpClient client = new CoordinatorHttpClient("http://127.0.0.1:" + closedPort, "t");
        assertThatThrownBy(() -> client.get("/coordinator/v1/status"))
            .isInstanceOf(UncheckedIOException.class)
            .hasMessageStartingWith("coordinator request GET http://127.0.0.1:" + closedPort
                + "/coordinator/v1/status failed: ");
    }

    private void handle(final HttpExchange exchange) throws IOException {
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
        requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath() + " "
            + exchange.getRequestHeaders().getFirst("Authorization") + " "
            + (contentType == null ? "-" : contentType) + " " + body);
        byte[] bytes = ("ok " + exchange.getRequestMethod()).getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
