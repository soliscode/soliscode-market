/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.eventfeed.reference.AdminRestSnapshotSource;
import com.soliscode.market.eventfeed.reference.SnapshotUnavailableException;
import com.sun.net.httpserver.HttpServer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AdminRestSnapshotSourceTest {

    private final Map<String, String> headers = new ConcurrentHashMap<>();
    private HttpServer server;
    private String baseUrl;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/admin/firms", exchange -> {
            headers.put("accept", String.valueOf(exchange.getRequestHeaders().getFirst("Accept")));
            headers.put("key", String.valueOf(exchange.getRequestHeaders().getFirst("X-Admin-Key")));
            respond(exchange, 200, "{\"firms\":[{\"id\":10}]}");
        });
        server.createContext("/admin/broken", exchange -> respond(exchange, 200, "{not json"));
        server.createContext("/admin/forbidden", exchange -> respond(exchange, 401, "{}"));
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    @DisplayName("gets typed json with the api key")
    void getsTypedJsonWithTheApiKey() {
        AdminRestSnapshotSource source = new AdminRestSnapshotSource(baseUrl, "secret", Duration.ofSeconds(5));

        assertThat(source.get("/admin/firms").path("firms").get(0).path("id").asLong()).isEqualTo(10L);
        assertThat(headers).containsEntry("accept", "application/json").containsEntry("key", "secret");
    }

    @Test
    @DisplayName("sends no key when none is configured")
    void sendsNoKeyWhenNoneIsConfigured() {
        new AdminRestSnapshotSource(baseUrl, " ", Duration.ofSeconds(5)).get("/admin/firms");
        assertThat(headers).containsEntry("key", "null");
    }

    @Test
    @DisplayName("failures are snapshot unavailable")
    void failuresAreSnapshotUnavailable() throws IOException {
        AdminRestSnapshotSource source = new AdminRestSnapshotSource(baseUrl, null, Duration.ofSeconds(5));
        assertThatThrownBy(() -> source.get("/admin/forbidden"))
                .isInstanceOf(SnapshotUnavailableException.class).hasMessageContaining("401");
        assertThatThrownBy(() -> source.get("/admin/broken"))
                .isInstanceOf(SnapshotUnavailableException.class).hasMessageContaining("unparsable");

        int closedPort;
        try (ServerSocket probe = new ServerSocket(0)) {
            closedPort = probe.getLocalPort();
        }
        AdminRestSnapshotSource unreachable =
                new AdminRestSnapshotSource("http://127.0.0.1:" + closedPort, null, Duration.ofSeconds(2));
        assertThatThrownBy(() -> unreachable.get("/admin/firms")).isInstanceOf(SnapshotUnavailableException.class);
    }

    private static void respond(final com.sun.net.httpserver.HttpExchange exchange, final int status,
            final String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
