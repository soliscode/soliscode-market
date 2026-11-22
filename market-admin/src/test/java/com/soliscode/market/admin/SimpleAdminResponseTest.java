/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.AdminResponseStatus;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class SimpleAdminResponseTest {

    @Test
    @DisplayName("should create ok response")
    void shouldCreateOkResponse() {
        SimpleAdminResponse r = SimpleAdminResponse.ok(42L, 100L);
        assertThat(r.status()).isEqualTo(AdminResponseStatus.OK.wireValue());
        assertThat(r.correlationId()).isEqualTo(42L);
        assertThat(r.sequenceNumber()).isEqualTo(100L);
        assertThat(r.payload()).isEmpty();
    }

    @Test
    @DisplayName("should create error response")
    void shouldCreateErrorResponse() {
        SimpleAdminResponse r = SimpleAdminResponse.error(42L, "something broke");
        assertThat(r.status()).isEqualTo(AdminResponseStatus.ERROR.wireValue());
        assertThat(r.payload()).isEqualTo("something broke");
    }

    @Test
    @DisplayName("should create timeout response")
    void shouldCreateTimeoutResponse() {
        SimpleAdminResponse r = SimpleAdminResponse.timeout(42L, "sequencer");
        assertThat(r.status()).isEqualTo(AdminResponseStatus.TIMEOUT.wireValue());
        assertThat(r.payload()).contains("sequencer");
    }

    @Test
    @DisplayName("should create not found response")
    void shouldCreateNotFoundResponse() {
        SimpleAdminResponse r = SimpleAdminResponse.notFound(42L, "unknown instrument");
        assertThat(r.status()).isEqualTo(AdminResponseStatus.NOT_FOUND.wireValue());
        assertThat(r.payload()).contains("unknown instrument");
    }

    @Test
    @DisplayName("should create unauthorized response")
    void shouldCreateUnauthorizedResponse() {
        SimpleAdminResponse r = SimpleAdminResponse.unauthorized(42L);
        assertThat(r.status()).isEqualTo(AdminResponseStatus.UNAUTHORIZED.wireValue());
    }

    @Test
    @DisplayName("should create bad request response")
    void shouldCreateBadRequestResponse() {
        SimpleAdminResponse r = SimpleAdminResponse.badRequest(42L, "invalid param");
        assertThat(r.status()).isEqualTo(AdminResponseStatus.BAD_REQUEST.wireValue());
        assertThat(r.payload()).isEqualTo("invalid param");
    }

    @Test
    @DisplayName("should create rate limited response")
    void shouldCreateRateLimitedResponse() {
        SimpleAdminResponse r = SimpleAdminResponse.rateLimited(42L);
        assertThat(r.status()).isEqualTo(AdminResponseStatus.RATE_LIMITED.wireValue());
    }

    @Test
    @DisplayName("should implement admin response interface")
    void shouldImplementAdminResponseInterface() {
        SimpleAdminResponse r = new SimpleAdminResponse(0, 1L, 2L, "payload");
        assertThat(r.status()).isEqualTo(0);
        assertThat(r.correlationId()).isEqualTo(1L);
        assertThat(r.sequenceNumber()).isEqualTo(2L);
        assertThat(r.payload()).isEqualTo("payload");
    }
}
