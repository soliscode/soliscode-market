/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin.response;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import com.soliscode.market.admin.SimpleAdminResponse;
import com.soliscode.market.api.AdminResponseStatus;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class AdminResponseConverterTest {

    private final AdminResponseConverter converter = new AdminResponseConverter();

    @Test
    @DisplayName("ok returns 200 with response body")
    void okReturns200WithResponseBody() {
        SimpleAdminResponse response = SimpleAdminResponse.ok(1L, 42L);

        ResponseEntity<?> entity = converter.toResponseEntity(response, "halt", "AAPL");

        assertThat(entity.getStatusCode()).isEqualTo(HttpStatus.OK);
        AdminResponseBody body = (AdminResponseBody) entity.getBody();
        assertThat(body).isNotNull();
        assertThat(body.status()).isEqualTo("OK");
        assertThat(body.command()).isEqualTo("halt");
        assertThat(body.instrument()).isEqualTo("AAPL");
        assertThat(body.sequenceNumber()).isEqualTo(42L);
    }

    @Test
    @DisplayName("T-0588: a release queued for the deciding replica is 202 with its JSON; one not queued is 503")
    void acceptedIs202AndUnavailable503() {
        ResponseEntity<?> accepted = converter.toQueryResponseEntity(new SimpleAdminResponse(
                AdminResponseStatus.ACCEPTED.wireValue(), 1L, 0L, "{\"detail\":\"queued\"}"), "breach-release");
        assertThat(accepted.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(accepted.getBody()).isEqualTo("{\"detail\":\"queued\"}");

        ResponseEntity<?> unavailable = converter.toQueryResponseEntity(new SimpleAdminResponse(
                AdminResponseStatus.UNAVAILABLE.wireValue(), 1L, 0L, "not queued"), "breach-release");
        assertThat(unavailable.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(((AdminErrorBody) unavailable.getBody()).status()).isEqualTo("UNAVAILABLE");
    }

    @Test
    @DisplayName("ok null instrument body has null instrument")
    void okNullInstrumentBodyHasNullInstrument() {
        SimpleAdminResponse response = SimpleAdminResponse.ok(1L, 0L);

        ResponseEntity<?> entity = converter.toResponseEntity(response, "query-health", null);

        assertThat(entity.getStatusCode()).isEqualTo(HttpStatus.OK);
        AdminResponseBody body = (AdminResponseBody) entity.getBody();
        assertThat(body).isNotNull();
        assertThat(body.instrument()).isNull();
    }

    @Test
    @DisplayName("error returns 500")
    void errorReturns500() {
        SimpleAdminResponse response = SimpleAdminResponse.error(1L, "something failed");

        ResponseEntity<?> entity = converter.toResponseEntity(response, "halt", null);

        assertThat(entity.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        AdminErrorBody body = (AdminErrorBody) entity.getBody();
        assertThat(body).isNotNull();
        assertThat(body.status()).isEqualTo("ERROR");
        assertThat(body.message()).isEqualTo("something failed");
    }

    @Test
    @DisplayName("timeout returns 504")
    void timeoutReturns504() {
        SimpleAdminResponse response = SimpleAdminResponse.timeout(1L, "sequencer");

        ResponseEntity<?> entity = converter.toResponseEntity(response, "halt", null);

        assertThat(entity.getStatusCode()).isEqualTo(HttpStatus.GATEWAY_TIMEOUT);
        AdminErrorBody body = (AdminErrorBody) entity.getBody();
        assertThat(body).isNotNull();
        assertThat(body.status()).isEqualTo("TIMEOUT");
    }

    @Test
    @DisplayName("not found returns 404")
    void notFoundReturns404() {
        SimpleAdminResponse response = SimpleAdminResponse.notFound(1L, "instrument not found");

        ResponseEntity<?> entity = converter.toResponseEntity(response, "halt", "AAPL");

        assertThat(entity.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        AdminErrorBody body = (AdminErrorBody) entity.getBody();
        assertThat(body).isNotNull();
        assertThat(body.status()).isEqualTo("NOT_FOUND");
        assertThat(body.message()).isEqualTo("instrument not found");
    }

    @Test
    @DisplayName("unauthorized returns 401")
    void unauthorizedReturns401() {
        SimpleAdminResponse response = SimpleAdminResponse.unauthorized(1L);

        ResponseEntity<?> entity = converter.toResponseEntity(response, "halt", null);

        assertThat(entity.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    @DisplayName("bad request returns 400")
    void badRequestReturns400() {
        SimpleAdminResponse response = SimpleAdminResponse.badRequest(1L, "bad input");

        ResponseEntity<?> entity = converter.toResponseEntity(response, "halt", null);

        assertThat(entity.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    @DisplayName("rate limited returns 429")
    void rateLimitedReturns429() {
        SimpleAdminResponse response = SimpleAdminResponse.rateLimited(1L);

        ResponseEntity<?> entity = converter.toResponseEntity(response, "halt", null);

        assertThat(entity.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
    }

    @Test
    @DisplayName("invalid state returns 409")
    void invalidStateReturns409() {
        SimpleAdminResponse response = new SimpleAdminResponse(
                AdminResponseStatus.INVALID_STATE.wireValue(), 1L, 0, "state conflict");

        ResponseEntity<?> entity = converter.toResponseEntity(response, "halt", null);

        assertThat(entity.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    @DisplayName("not leader returns 503")
    void notLeaderReturns503() {
        SimpleAdminResponse response = new SimpleAdminResponse(
                AdminResponseStatus.NOT_LEADER.wireValue(), 1L, 0, "not leader");

        ResponseEntity<?> entity = converter.toResponseEntity(response, "halt", null);

        assertThat(entity.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    }

    @Test
    @DisplayName("unknown status returns 500 with unknown name")
    void unknownStatusReturns500WithUnknownName() {
        SimpleAdminResponse response = new SimpleAdminResponse(99, 1L, 0, "unknown");

        ResponseEntity<?> entity = converter.toResponseEntity(response, "halt", null);

        assertThat(entity.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        AdminErrorBody body = (AdminErrorBody) entity.getBody();
        assertThat(body).isNotNull();
        assertThat(body.status()).isEqualTo("UNKNOWN");
    }

    @Test
    @DisplayName("non ok blank payload uses status name as message")
    void nonOkBlankPayloadUsesStatusNameAsMessage() {
        SimpleAdminResponse response = new SimpleAdminResponse(
                AdminResponseStatus.ERROR.wireValue(), 1L, 0, "");

        ResponseEntity<?> entity = converter.toResponseEntity(response, "halt", null);

        AdminErrorBody body = (AdminErrorBody) entity.getBody();
        assertThat(body).isNotNull();
        assertThat(body.message()).isEqualTo("ERROR");
    }
}
