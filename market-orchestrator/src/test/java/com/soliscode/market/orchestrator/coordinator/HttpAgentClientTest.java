/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.coordinator;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.orchestrator.agentclient.AgentClient;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Unit tests for [HttpAgentClient] against a local HTTP server standing in for a host's agent.
@Tag("unit")
class HttpAgentClientTest {

    /// A scripted reply.
    private record Reply(int status, String body) { }

    private final Map<String, Reply> replies = new ConcurrentHashMap<>();
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private HttpServer server;
    private HttpAgentClient client;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        client = new HttpAgentClient(host -> base, "secret");
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    @DisplayName("start posts the command with the bearer token and returns the reported pid")
    void startPostsTheCommand() {
        replies.put("POST /agent/v1/processes/audit/start", new Reply(200, "{\"pid\":4242}"));
        AgentClient.ProcessLaunchResult result = client.startProcess("h1", "audit", List.of("java", "-jar", "a.jar"));
        assertThat(result.pid()).isEqualTo(4242L);
        assertThat(result.command()).containsExactly("java", "-jar", "a.jar");
        assertThat(requests).containsExactly("POST /agent/v1/processes/audit/start Bearer secret application/json "
            + "{\"command\":[\"java\",\"-jar\",\"a.jar\"]}");
    }

    @Test
    @DisplayName("stop reports whether the process stopped gracefully")
    void stopReportsGraceful() {
        replies.put("POST /agent/v1/processes/audit/stop", new Reply(200, "{\"graceful\":true}"));
        assertThat(client.stopProcess("h1", "audit")).isTrue();
        replies.put("POST /agent/v1/processes/audit/stop", new Reply(200, "{}"));
        assertThat(client.stopProcess("h1", "audit")).isFalse();
    }

    @Test
    @DisplayName("status reads the process's state, is empty for an unknown role, and fails on another error")
    void statusReadsTheState() {
        replies.put("GET /agent/v1/processes/audit/status", new Reply(200,
            "{\"role\":\"audit\",\"running\":true,\"pid\":7,\"startedAtNs\":11,\"lastExitCode\":0,"
                + "\"circuitBreakerOpen\":false,\"ready\":false}"));
        assertThat(client.processStatus("h1", "audit"))
            .contains(new AgentClient.ProcessStatusResult("audit", true, 7L, 11L, 0, false, false));
        assertThat(requests.get(0)).isEqualTo("GET /agent/v1/processes/audit/status Bearer secret - ");

        replies.put("GET /agent/v1/processes/audit/status", new Reply(404, "no such role"));
        assertThat(client.processStatus("h1", "audit")).isEmpty();

        replies.put("GET /agent/v1/processes/audit/status", new Reply(500, "boom"));
        assertThatThrownBy(() -> client.processStatus("h1", "audit"))
            .isInstanceOf(AgentClient.AgentCallException.class)
            .hasMessage("agent h1 GET /processes/audit/status status=500 body=boom");
    }

    @Test
    @DisplayName("a breaker reset is posted, and a refused one fails")
    void resetBreakerPosts() {
        replies.put("POST /agent/v1/processes/audit/breaker/reset", new Reply(204, ""));
        client.resetBreaker("h1", "audit");
        assertThat(requests).hasSize(1);
        replies.put("POST /agent/v1/processes/audit/breaker/reset", new Reply(403, "denied"));
        assertThatThrownBy(() -> client.resetBreaker("h1", "audit"))
            .isInstanceOf(AgentClient.AgentCallException.class)
            .hasMessageContaining("status=403 body=denied");
    }

    @Test
    @DisplayName("an agent that cannot be reached is an I/O error, and an empty host report")
    void unreachableAgent() throws IOException {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        HttpAgentClient unreachable = new HttpAgentClient(host -> "http://127.0.0.1:" + closedPort, "secret");
        assertThatThrownBy(() -> unreachable.stopProcess("h9", "audit"))
            .isInstanceOf(AgentClient.AgentCallException.class)
            .hasMessageStartingWith("agent h9 POST /processes/audit/stop I/O error: ")
            .hasCauseInstanceOf(IOException.class);
        assertThat(unreachable.hostReport("h9")).isEmpty();
    }

    private void handle(final HttpExchange exchange) throws IOException {
        String key = exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath();
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
        requests.add(key + " " + exchange.getRequestHeaders().getFirst("Authorization") + " "
            + (contentType == null ? "-" : contentType) + " " + body);
        Reply reply = replies.getOrDefault(key, new Reply(404, "not found"));
        byte[] bytes = reply.body().getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(reply.status(), bytes.length == 0 ? -1 : bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
