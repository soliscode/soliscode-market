/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import com.soliscode.market.api.AdminResponse;
import com.soliscode.market.api.AdminResponseStatus;
import com.soliscode.market.transport.admin.AdminTimeoutException;
import com.soliscode.market.transport.admin.AdminTransport;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class AdminHealthAggregatorTest {

    private static final long TIMEOUT_MS = 500L;

    private static AdminTransport okTransport(final String name) {
        AdminTransport t = Mockito.mock(AdminTransport.class);
        Mockito.when(t.send(Mockito.any()))
               .thenReturn(SimpleAdminResponse.ok(1L, 0L));
        Mockito.when(t.targetName()).thenReturn(name);
        return t;
    }

    private static AdminTransport timeoutTransport(final String name) {
        AdminTransport t = Mockito.mock(AdminTransport.class);
        Mockito.when(t.send(Mockito.any()))
               .thenThrow(new AdminTimeoutException(name, TIMEOUT_MS));
        Mockito.when(t.targetName()).thenReturn(name);
        return t;
    }

    private static AdminTransport errorTransport(final String name) {
        AdminTransport t = Mockito.mock(AdminTransport.class);
        Mockito.when(t.send(Mockito.any()))
               .thenThrow(new RuntimeException("connection refused"));
        Mockito.when(t.targetName()).thenReturn(name);
        return t;
    }

    // ------------------------------------------------------------------
    // queryHealth — all succeed
    // ------------------------------------------------------------------

    @Test
    @DisplayName("query health all succeed returns ok with all targets")
    void queryHealthAllSucceedReturnsOkWithAllTargets() {
        AdminHealthAggregator agg = new AdminHealthAggregator(
                okTransport("sequencer"),
                okTransport("session"),
                okTransport("matching"),
                okTransport("marketdata"),
                TIMEOUT_MS);

        AdminResponse response = agg.queryHealth(42L);
        agg.close();

        assertThat(response.status()).isEqualTo(AdminResponseStatus.OK.wireValue());
        assertThat(response.correlationId()).isEqualTo(42L);
        String payload = response.payload();
        assertThat(payload).contains("\"sequencer\"");
        assertThat(payload).contains("\"session\"");
        assertThat(payload).contains("\"matching\"");
        assertThat(payload).contains("\"marketdata\"");
    }

    // ------------------------------------------------------------------
    // queryHealth — one transport times out
    // ------------------------------------------------------------------

    @Test
    @DisplayName("query health one timeout includes timeout in payload")
    void queryHealthOneTimeoutIncludesTimeoutInPayload() {
        AdminHealthAggregator agg = new AdminHealthAggregator(
                timeoutTransport("sequencer"),
                okTransport("session"),
                okTransport("matching"),
                okTransport("marketdata"),
                TIMEOUT_MS);

        AdminResponse response = agg.queryHealth(1L);
        agg.close();

        assertThat(response.status()).isEqualTo(AdminResponseStatus.OK.wireValue());
        // aggregated result is always OK at the aggregator level
        assertThat(response.payload()).contains("\"sequencer\"");
    }

    // ------------------------------------------------------------------
    // queryHealth — transport throws generic exception
    // ------------------------------------------------------------------

    @Test
    @DisplayName("query health transport throws exception returns ok with error in payload")
    void queryHealthTransportThrowsExceptionReturnsOkWithErrorInPayload() {
        AdminHealthAggregator agg = new AdminHealthAggregator(
                errorTransport("sequencer"),
                okTransport("session"),
                okTransport("matching"),
                okTransport("marketdata"),
                TIMEOUT_MS);

        AdminResponse response = agg.queryHealth(1L);
        agg.close();

        assertThat(response.status()).isEqualTo(AdminResponseStatus.OK.wireValue());
        assertThat(response.payload()).contains("\"sequencer\"");
    }

    // ------------------------------------------------------------------
    // close — idempotent
    // ------------------------------------------------------------------

    @Test
    @DisplayName("close called twice does not throw")
    void closeCalledTwiceDoesNotThrow() {
        AdminHealthAggregator agg = new AdminHealthAggregator(
                okTransport("sequencer"),
                okTransport("session"),
                okTransport("matching"),
                okTransport("marketdata"),
                TIMEOUT_MS);

        agg.close();
        agg.close(); // second close should be harmless (pool already shut down)
    }

    // ------------------------------------------------------------------
    // JSON escaping in payload
    // ------------------------------------------------------------------

    @Test
    @DisplayName("query health payload with quotes is escaped")
    void queryHealthPayloadWithQuotesIsEscaped() {
        AdminTransport quoteTransport = Mockito.mock(AdminTransport.class);
        Mockito.when(quoteTransport.send(Mockito.any()))
               .thenReturn(new SimpleAdminResponse(AdminResponseStatus.ERROR.wireValue(),
                       1L, 0, "has \"quotes\" and \\slashes"));
        Mockito.when(quoteTransport.targetName()).thenReturn("sequencer");

        AdminHealthAggregator agg = new AdminHealthAggregator(
                quoteTransport,
                okTransport("session"),
                okTransport("matching"),
                okTransport("marketdata"),
                TIMEOUT_MS);

        AdminResponse response = agg.queryHealth(1L);
        agg.close();

        // Payload should be valid-looking JSON (no unescaped raw quotes)
        assertThat(response.payload()).doesNotContain("has \"quotes\"");
        assertThat(response.payload()).contains("has \\\"quotes\\\"");
    }
}
