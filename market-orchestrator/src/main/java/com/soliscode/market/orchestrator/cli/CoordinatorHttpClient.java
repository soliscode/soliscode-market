/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.cli;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import org.jspecify.annotations.Nullable;

/// Thin `java.net.http.HttpClient` wrapper used by every CLI subcommand
/// to talk to the coordinator's REST API.
///
/// Auth: bearer token via the `MARKET_ORCHESTRATOR_TOKEN` env var (set
/// by the operator) — mTLS in Phase 8 hardening.
public final class CoordinatorHttpClient {

    private final HttpClient http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(2))
        .build();
    private final String baseUrl;
    private final String bearerToken;

    /// Creates a client pointed at the coordinator's base URL.
    ///
    /// @param baseUrlArg the coordinator base URL (e.g. `http://coordinator.us-east-prod:8080`)
    /// @param bearerTokenArg the bearer token for auth, or null/blank for none
    public CoordinatorHttpClient(final String baseUrlArg, final String bearerTokenArg) {
        if (baseUrlArg == null || baseUrlArg.isBlank()) {
            throw new IllegalArgumentException(
                "baseUrl required (e.g. http://coordinator.us-east-prod:8080)");
        }
        this.baseUrl = baseUrlArg.endsWith("/")
            ? baseUrlArg.substring(0, baseUrlArg.length() - 1) : baseUrlArg;
        this.bearerToken = bearerTokenArg == null ? "" : bearerTokenArg;
    }

    /// Issues a GET against the coordinator at the given path.
    ///
    /// @param path the request path, relative to the base URL
    /// @return the HTTP response with its body as a string
    public HttpResponse<String> get(final String path) {
        return send("GET", path, null);
    }

    /// Issues a POST against the coordinator at the given path.
    ///
    /// @param path the request path, relative to the base URL
    /// @param body the JSON request body, or null for an empty body
    /// @return the HTTP response with its body as a string
    public HttpResponse<String> post(final String path, final @Nullable String body) {
        return send("POST", path, body);
    }

    private HttpResponse<String> send(final String method, final String path, final @Nullable String body) {
        String url = baseUrl + (path.startsWith("/") ? path : "/" + path);
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(10));
        if (!bearerToken.isBlank()) {
            b.header("Authorization", "Bearer " + bearerToken);
        }
        switch (method) {
            case "GET" -> b.GET();
            case "POST" -> {
                b.header("Content-Type", "application/json");
                b.POST(body == null
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
            }
            default -> throw new IllegalArgumentException("unsupported method " + method);
        }
        try {
            return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        } catch (final IOException e) {
            throw new UncheckedIOException(
                "coordinator request " + method + " " + url + " failed: " + e.getMessage(), e);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted calling coordinator", e);
        }
    }
}
