package com.soliscode.market.admin;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.AdminResponseStatus;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class SimpleAdminResponseTest {

    @Test
    void should_createOkResponse() {
        SimpleAdminResponse r = SimpleAdminResponse.ok(42L, 100L);
        assertThat(r.status()).isEqualTo(AdminResponseStatus.OK.wireValue());
        assertThat(r.correlationId()).isEqualTo(42L);
        assertThat(r.sequenceNumber()).isEqualTo(100L);
        assertThat(r.payload()).isEmpty();
    }

    @Test
    void should_createErrorResponse() {
        SimpleAdminResponse r = SimpleAdminResponse.error(42L, "something broke");
        assertThat(r.status()).isEqualTo(AdminResponseStatus.ERROR.wireValue());
        assertThat(r.payload()).isEqualTo("something broke");
    }

    @Test
    void should_createTimeoutResponse() {
        SimpleAdminResponse r = SimpleAdminResponse.timeout(42L, "sequencer");
        assertThat(r.status()).isEqualTo(AdminResponseStatus.TIMEOUT.wireValue());
        assertThat(r.payload()).contains("sequencer");
    }

    @Test
    void should_createNotFoundResponse() {
        SimpleAdminResponse r = SimpleAdminResponse.notFound(42L, "unknown instrument");
        assertThat(r.status()).isEqualTo(AdminResponseStatus.NOT_FOUND.wireValue());
        assertThat(r.payload()).contains("unknown instrument");
    }

    @Test
    void should_createUnauthorizedResponse() {
        SimpleAdminResponse r = SimpleAdminResponse.unauthorized(42L);
        assertThat(r.status()).isEqualTo(AdminResponseStatus.UNAUTHORIZED.wireValue());
    }

    @Test
    void should_createBadRequestResponse() {
        SimpleAdminResponse r = SimpleAdminResponse.badRequest(42L, "invalid param");
        assertThat(r.status()).isEqualTo(AdminResponseStatus.BAD_REQUEST.wireValue());
        assertThat(r.payload()).isEqualTo("invalid param");
    }

    @Test
    void should_createRateLimitedResponse() {
        SimpleAdminResponse r = SimpleAdminResponse.rateLimited(42L);
        assertThat(r.status()).isEqualTo(AdminResponseStatus.RATE_LIMITED.wireValue());
    }

    @Test
    void should_implementAdminResponseInterface() {
        SimpleAdminResponse r = new SimpleAdminResponse(0, 1L, 2L, "payload");
        assertThat(r.status()).isEqualTo(0);
        assertThat(r.correlationId()).isEqualTo(1L);
        assertThat(r.sequenceNumber()).isEqualTo(2L);
        assertThat(r.payload()).isEqualTo("payload");
    }
}
