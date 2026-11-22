/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.reference;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import org.jspecify.annotations.Nullable;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/// [AdminSnapshotSource] over HTTP with the JDK client (T-0189).
///
/// Sends `Accept: application/json`, which routes shared paths such as `/admin/sessions` to the
/// typed (ADR-015) controllers rather than the legacy ones, and `X-Admin-Key` when a key is
/// configured (the venue's `market.admin.rest.api-key` / credentials file; with neither set the
/// venue leaves `/admin/**` unauthenticated, which is acceptable on a dev host only).
///
/// Thread safety: safe for concurrent use (the JDK client is).
public final class AdminRestSnapshotSource implements AdminSnapshotSource {

    /// The venue's admin API key header.
    public static final String API_KEY_HEADER = "X-Admin-Key";

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final String baseUrl;
    private final @Nullable String apiKey;
    private final Duration timeout;
    private final HttpClient http;

    /// Creates a source.
    ///
    /// @param baseUrlArg the admin-active process's base URL, e.g. `http://venue-host:8080`
    /// @param apiKeyArg the `X-Admin-Key` value, or `null` to send none
    /// @param timeoutArg per-request timeout
    public AdminRestSnapshotSource(final String baseUrlArg, final @Nullable String apiKeyArg,
            final Duration timeoutArg) {
        this.baseUrl = baseUrlArg.endsWith("/") ? baseUrlArg.substring(0, baseUrlArg.length() - 1) : baseUrlArg;
        this.apiKey = apiKeyArg == null || apiKeyArg.isBlank() ? null : apiKeyArg;
        this.timeout = timeoutArg;
        this.http = HttpClient.newBuilder().connectTimeout(timeoutArg).build();
    }

    @Override
    public JsonNode get(final String path) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(timeout)
                .header("Accept", "application/json")
                .GET();
        if (apiKey != null) {
            request.header(API_KEY_HEADER, apiKey);
        }
        HttpResponse<String> response;
        try {
            response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        } catch (final IOException e) {
            throw new SnapshotUnavailableException("GET " + path + " failed: " + e.getMessage(), e);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SnapshotUnavailableException("GET " + path + " interrupted", e);
        }
        if (response.statusCode() / 100 != 2) {
            throw new SnapshotUnavailableException("GET " + path + " returned HTTP " + response.statusCode());
        }
        try {
            return JSON.readTree(response.body());
        } catch (final JacksonException e) {
            throw new SnapshotUnavailableException("GET " + path + " returned unparsable JSON", e);
        }
    }
}
