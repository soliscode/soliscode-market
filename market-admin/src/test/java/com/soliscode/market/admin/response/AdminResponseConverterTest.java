package com.soliscode.market.admin.response;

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
    void ok_returns200_withResponseBody() {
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
    void ok_nullInstrument_bodyHasNullInstrument() {
        SimpleAdminResponse response = SimpleAdminResponse.ok(1L, 0L);

        ResponseEntity<?> entity = converter.toResponseEntity(response, "query-health", null);

        assertThat(entity.getStatusCode()).isEqualTo(HttpStatus.OK);
        AdminResponseBody body = (AdminResponseBody) entity.getBody();
        assertThat(body).isNotNull();
        assertThat(body.instrument()).isNull();
    }

    @Test
    void error_returns500() {
        SimpleAdminResponse response = SimpleAdminResponse.error(1L, "something failed");

        ResponseEntity<?> entity = converter.toResponseEntity(response, "halt", null);

        assertThat(entity.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        AdminErrorBody body = (AdminErrorBody) entity.getBody();
        assertThat(body).isNotNull();
        assertThat(body.status()).isEqualTo("ERROR");
        assertThat(body.message()).isEqualTo("something failed");
    }

    @Test
    void timeout_returns504() {
        SimpleAdminResponse response = SimpleAdminResponse.timeout(1L, "sequencer");

        ResponseEntity<?> entity = converter.toResponseEntity(response, "halt", null);

        assertThat(entity.getStatusCode()).isEqualTo(HttpStatus.GATEWAY_TIMEOUT);
        AdminErrorBody body = (AdminErrorBody) entity.getBody();
        assertThat(body).isNotNull();
        assertThat(body.status()).isEqualTo("TIMEOUT");
    }

    @Test
    void notFound_returns404() {
        SimpleAdminResponse response = SimpleAdminResponse.notFound(1L, "instrument not found");

        ResponseEntity<?> entity = converter.toResponseEntity(response, "halt", "AAPL");

        assertThat(entity.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        AdminErrorBody body = (AdminErrorBody) entity.getBody();
        assertThat(body).isNotNull();
        assertThat(body.status()).isEqualTo("NOT_FOUND");
        assertThat(body.message()).isEqualTo("instrument not found");
    }

    @Test
    void unauthorized_returns401() {
        SimpleAdminResponse response = SimpleAdminResponse.unauthorized(1L);

        ResponseEntity<?> entity = converter.toResponseEntity(response, "halt", null);

        assertThat(entity.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void badRequest_returns400() {
        SimpleAdminResponse response = SimpleAdminResponse.badRequest(1L, "bad input");

        ResponseEntity<?> entity = converter.toResponseEntity(response, "halt", null);

        assertThat(entity.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void rateLimited_returns429() {
        SimpleAdminResponse response = SimpleAdminResponse.rateLimited(1L);

        ResponseEntity<?> entity = converter.toResponseEntity(response, "halt", null);

        assertThat(entity.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
    }

    @Test
    void invalidState_returns409() {
        SimpleAdminResponse response = new SimpleAdminResponse(
                AdminResponseStatus.INVALID_STATE.wireValue(), 1L, 0, "state conflict");

        ResponseEntity<?> entity = converter.toResponseEntity(response, "halt", null);

        assertThat(entity.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void notLeader_returns503() {
        SimpleAdminResponse response = new SimpleAdminResponse(
                AdminResponseStatus.NOT_LEADER.wireValue(), 1L, 0, "not leader");

        ResponseEntity<?> entity = converter.toResponseEntity(response, "halt", null);

        assertThat(entity.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    }

    @Test
    void unknownStatus_returns500_withUnknownName() {
        SimpleAdminResponse response = new SimpleAdminResponse(99, 1L, 0, "unknown");

        ResponseEntity<?> entity = converter.toResponseEntity(response, "halt", null);

        assertThat(entity.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        AdminErrorBody body = (AdminErrorBody) entity.getBody();
        assertThat(body).isNotNull();
        assertThat(body.status()).isEqualTo("UNKNOWN");
    }

    @Test
    void nonOk_blankPayload_usesStatusNameAsMessage() {
        SimpleAdminResponse response = new SimpleAdminResponse(
                AdminResponseStatus.ERROR.wireValue(), 1L, 0, "");

        ResponseEntity<?> entity = converter.toResponseEntity(response, "halt", null);

        AdminErrorBody body = (AdminErrorBody) entity.getBody();
        assertThat(body).isNotNull();
        assertThat(body.message()).isEqualTo("ERROR");
    }
}
