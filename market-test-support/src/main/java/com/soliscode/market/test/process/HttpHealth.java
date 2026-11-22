/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.process;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Predicate;
import java.util.function.Supplier;

import org.jspecify.annotations.Nullable;

/// Waits for a process the tests started (etcd, an orchestrator JVM) to answer its HTTP health
/// endpoint.
public final class HttpHealth {

    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(2);

    private HttpHealth() {
    }

    /// Polls `url` until it answers 200 with a body `healthy` accepts.
    ///
    /// @param url the health endpoint
    /// @param process the process serving it
    /// @param healthy whether a 200's body says the process is healthy
    /// @param timeout how long to wait
    /// @param poll how long to wait between requests
    /// @param exited the failure message when the process exits first
    /// @param timedOut the failure message when the timeout passes; the last failed answer follows it
    /// @throws IllegalStateException if the process exits or the timeout passes first
    /// @throws InterruptedException if interrupted while waiting
    public static void await(final URI url, final Process process, final Predicate<String> healthy,
            final Duration timeout, final Duration poll, final Supplier<String> exited,
            final Supplier<String> timedOut) throws InterruptedException {
        HttpClient http = HttpClient.newBuilder().connectTimeout(REQUEST_TIMEOUT).build();
        HttpRequest request = HttpRequest.newBuilder(url).timeout(REQUEST_TIMEOUT).GET().build();
        long deadline = System.nanoTime() + timeout.toNanos();
        String lastError = "none";
        while (System.nanoTime() < deadline) {
            if (!process.isAlive()) {
                throw new IllegalStateException(exited.get());
            }
            String failure = check(http, request, healthy);
            if (failure == null) {
                return;
            }
            lastError = failure;
            LockSupport.parkNanos(poll.toNanos());
        }
        throw new IllegalStateException(timedOut.get() + " (lastError=" + lastError + ")");
    }

    /// One health request.
    ///
    /// @return `null` if healthy, otherwise what was wrong
    private static @Nullable String check(final HttpClient http, final HttpRequest request,
            final Predicate<String> healthy) throws InterruptedException {
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200 && healthy.test(response.body())) {
                return null;
            }
            return "status " + response.statusCode() + " body=" + response.body();
        } catch (final IOException e) {
            return e.toString();
        }
    }
}
