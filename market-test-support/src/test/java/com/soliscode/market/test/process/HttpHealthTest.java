/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.process;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// The health wait against a loopback HTTP server.
@Tag("integration")
class HttpHealthTest {

    private static final Duration POLL = Duration.ofMillis(5);

    private HttpServer server;
    private final AtomicInteger requests = new AtomicInteger();
    private volatile int healthyFrom = 1;
    private boolean stopped;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/health", exchange -> {
            int n = requests.incrementAndGet();
            boolean healthy = n >= healthyFrom;
            byte[] body = (healthy ? "{\"health\":\"true\"}" : "{\"health\":\"false\"}")
                    .getBytes(StandardCharsets.US_ASCII);
            exchange.sendResponseHeaders(n % 2 == 0 && !healthy ? 503 : 200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        if (!stopped) {
            server.stop(0);
        }
    }

    @Test
    void aHealthyAnswerEndsTheWait() throws InterruptedException {
        healthyFrom = 4;

        HttpHealth.await(url(), alive(), body -> body.contains("\"health\":\"true\""), Duration.ofSeconds(10), POLL,
                () -> "exited", () -> "timed out");

        assertThat(requests).hasValue(4);
    }

    @Test
    void aProcessThatExitsFailsTheWait() {
        Process process = mock(Process.class);
        when(process.isAlive()).thenReturn(false);

        assertThatThrownBy(() -> HttpHealth.await(url(), process, body -> true, Duration.ofSeconds(10), POLL,
                () -> "exited with 3", () -> "timed out"))
                .isInstanceOf(IllegalStateException.class).hasMessage("exited with 3");
        assertThat(requests).hasValue(0);
    }

    @Test
    void theTimeoutReportsTheLastAnswer() {
        healthyFrom = Integer.MAX_VALUE;

        assertThatThrownBy(() -> HttpHealth.await(url(), alive(), body -> body.contains("\"health\":\"true\""),
                Duration.ofMillis(150), POLL, () -> "exited", () -> "not healthy"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("not healthy (lastError=status ")
                .hasMessageContaining("{\"health\":\"false\"}");
    }

    @Test
    void anUnreachableEndpointIsReportedAsTheLastError() {
        int port = server.getAddress().getPort();
        server.stop(0);
        stopped = true;

        assertThatThrownBy(() -> HttpHealth.await(URI.create("http://127.0.0.1:" + port + "/health"), alive(),
                body -> true, Duration.ofMillis(150), POLL, () -> "exited", () -> "unreachable"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("unreachable (lastError=java.net.ConnectException");
    }

    private URI url() {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/health");
    }

    private static Process alive() {
        Process process = mock(Process.class);
        when(process.isAlive()).thenReturn(true);
        return process;
    }
}
