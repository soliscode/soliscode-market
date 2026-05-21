package com.soliscode.market.admin;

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
    void queryHealth_allSucceed_returnsOkWithAllTargets() {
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
    void queryHealth_oneTimeout_includesTimeoutInPayload() {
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
    void queryHealth_transportThrowsException_returnsOkWithErrorInPayload() {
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
    void close_calledTwice_doesNotThrow() {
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
    void queryHealth_payloadWithQuotes_isEscaped() {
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
