/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.coordinator;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.orchestrator.agentclient.AgentClient;
import com.soliscode.market.orchestrator.host.HostStateReport;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/// Production `java.net.http.HttpClient`-backed implementation of
/// [AgentClient]. Talks to the agent on each host via the REST API from
/// Phase 2 ([com.soliscode.market.orchestrator.agent.AgentRestApi]).
///
/// **Auth**: v1 uses a shared bearer token configured per coordinator.
/// Production hardens to mTLS — out of scope for this phase but
/// documented in F-036 design.md §1.3.
public final class HttpAgentClient implements AgentClient {

    private static final Logger LOG = LoggerFactory.getLogger(HttpAgentClient.class);
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(10);

    private final HttpClient http;
    private final Function<String, String> baseUrlFor;
    private final String bearerToken;
    private final ObjectMapper mapper;

    /// Creates an agent client that reaches each host's agent over HTTP.
    ///
    /// @param baseUrlForArg resolves a host id to its agent base URL
    /// @param bearerTokenArg the shared bearer token used to authenticate
    public HttpAgentClient(final Function<String, String> baseUrlForArg, final String bearerTokenArg) {
        this.http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2))
            .build();
        this.baseUrlFor = baseUrlForArg;
        this.bearerToken = bearerTokenArg;
        this.mapper = new ObjectMapper();
    }

    @Override
    public ProcessLaunchResult startProcess(final String hostId, final String role, final List<String> command) {
        String body;
        try {
            body = mapper.writeValueAsString(java.util.Map.of("command", command));
        } catch (final JacksonException e) {
            throw new AgentCallException("failed to encode start request", e);
        }
        HttpResponse<String> resp = call(hostId,
            "POST", "/processes/" + role + "/start", body);
        JsonNode node = parse(resp.body());
        long pid = node.path("pid").asLong(-1);
        return new ProcessLaunchResult(role, pid, command);
    }

    @Override
    public boolean stopProcess(final String hostId, final String role) {
        HttpResponse<String> resp = call(hostId,
            "POST", "/processes/" + role + "/stop", "");
        return parse(resp.body()).path("graceful").asBoolean(false);
    }

    @Override
    public Optional<ProcessStatusResult> processStatus(final String hostId, final String role) {
        HttpResponse<String> resp;
        try {
            resp = call(hostId, "GET", "/processes/" + role + "/status", null);
        } catch (final AgentCallException e) {
            if (e.getMessage() != null && e.getMessage().contains("status=404")) {
                return Optional.empty();
            }
            throw e;
        }
        JsonNode n = parse(resp.body());
        return Optional.of(new ProcessStatusResult(
            n.path("role").asString(role),
            n.path("running").asBoolean(false),
            n.path("pid").asLong(-1),
            n.path("startedAtNs").asLong(0),
            n.path("lastExitCode").asInt(-1),
            n.path("circuitBreakerOpen").asBoolean(false),
            n.path("ready").asBoolean(n.path("running").asBoolean(false))));
    }

    @Override
    public Optional<HostStateReport> hostReport(final String hostId) {
        HttpResponse<String> resp;
        try {
            resp = call(hostId, "GET", "/host-report", null);
        } catch (final AgentCallException e) {
            LOG.warn("hostReport({}) failed: {}", hostId, e.getMessage());
            return Optional.empty();
        }
        try {
            return Optional.of(mapper.readValue(resp.body(), HostStateReport.class));
        } catch (final JacksonException e) {
            throw new AgentCallException("failed to decode hostReport", e);
        }
    }

    @Override
    public void resetBreaker(final String hostId, final String role) {
        call(hostId, "POST", "/processes/" + role + "/breaker/reset", "");
    }

    private HttpResponse<String> call(final String hostId, final String method, final String path,
            final @Nullable String body) {
        String url = baseUrlFor.apply(hostId) + "/agent/v1" + path;
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
            .timeout(DEFAULT_TIMEOUT)
            .header("Authorization", "Bearer " + bearerToken);
        switch (method) {
            case "GET" -> b.GET();
            case "POST" -> {
                b.header("Content-Type", "application/json");
                b.POST(body == null
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
            }
            default -> throw new AgentCallException("unsupported method " + method);
        }
        try {
            HttpResponse<String> resp = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() / 100 != 2) {
                throw new AgentCallException("agent " + hostId + " " + method + " " + path
                    + " status=" + resp.statusCode() + " body=" + resp.body());
            }
            return resp;
        } catch (final java.io.IOException e) {
            throw new AgentCallException("agent " + hostId + " " + method + " " + path
                + " I/O error: " + e.getMessage(), e);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AgentCallException("interrupted calling agent " + hostId, e);
        }
    }

    private JsonNode parse(final String body) {
        try {
            return mapper.readTree(body);
        } catch (final JacksonException e) {
            throw new AgentCallException("malformed agent response body", e);
        }
    }
}
