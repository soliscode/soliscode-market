/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin.instrument;

import java.util.Map;
import java.util.Set;

import jakarta.servlet.http.HttpServletRequest;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import com.soliscode.market.admin.AdminApiKeyFilter;
import com.soliscode.market.api.InstrumentConfigOverrides;
import com.soliscode.market.api.Principal;
import com.soliscode.market.refdata.InMemoryInstrumentService;

import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0312: `rfqShowSizeToDealers` on `POST` and `PATCH /admin/instruments`: set, kept, cleared, and a value
/// that is not a JSON boolean answered with 400.
@Tag("unit")
class AdminInstrumentRfqShowSizeTest {

    private static final String NOT_A_BOOLEAN = "rfqShowSizeToDealers must be true, false or null";

    @SuppressWarnings("NullAway")
    private InMemoryInstrumentService instruments;
    @SuppressWarnings("NullAway")
    private AdminInstrumentRestController controller;
    @SuppressWarnings("NullAway")
    private HttpServletRequest request;

    @BeforeEach
    void setUp() {
        instruments = new InMemoryInstrumentService();
        controller = new AdminInstrumentRestController(instruments, 1000L);
        request = Mockito.mock(HttpServletRequest.class);
        Mockito.when(request.getAttribute(AdminApiKeyFilter.REQUEST_ATTRIBUTE))
                .thenReturn(new Principal("test-op", Set.of("VENUE_OPERATOR"), "test"));
    }

    private static ObjectNode createBody() {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("id", 1);
        body.put("symbol", "UST10Y");
        body.put("tick", "0.01");
        body.put("lotSize", 1L);
        body.put("tradingMode", "RFQ");
        body.put("reason", "listing");
        return body;
    }

    private static ObjectNode patch() {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("reason", "size");
        return body;
    }

    private InstrumentConfigOverrides overrides() {
        return instruments.findInstrument(1).orElseThrow().configOverrides();
    }

    @SuppressWarnings("unchecked")
    private static String reason(final ResponseEntity<?> response) {
        return String.valueOf(((Map<String, Object>) response.getBody()).get("reason"));
    }

    @Test
    @DisplayName("POST sets the size hidden or shown")
    void postSetsTheSetting() {
        ObjectNode body = createBody();
        body.put("rfqShowSizeToDealers", false);
        assertThat(controller.createInstrument(body, request).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(overrides().rfqShowSizeToDealers()).isFalse();

        ObjectNode shown = createBody();
        shown.put("id", 2);
        shown.put("symbol", "UST30Y");
        shown.put("rfqShowSizeToDealers", true);
        assertThat(controller.createInstrument(shown, request).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(instruments.findInstrument(2).orElseThrow().configOverrides().rfqShowSizeToDealers()).isTrue();
    }

    @Test
    @DisplayName("POST without it leaves it to the group")
    void postWithoutItLeavesItToTheGroup() {
        ObjectNode body = createBody();
        body.putNull("rfqShowSizeToDealers");
        assertThat(controller.createInstrument(body, request).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(overrides()).isEqualTo(InstrumentConfigOverrides.NONE);
    }

    @Test
    @DisplayName("POST refuses a value that is not a boolean")
    void postRefusesAValueThatIsNotABoolean() {
        ObjectNode body = createBody();
        body.put("rfqShowSizeToDealers", "false");
        ResponseEntity<?> response = controller.createInstrument(body, request);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(reason(response)).isEqualTo(NOT_A_BOOLEAN);
        assertThat(instruments.findInstrument(1)).isEmpty();
    }

    @Test
    @DisplayName("PATCH sets keeps and clears the setting")
    void patchSetsKeepsAndClearsTheSetting() {
        assertThat(controller.createInstrument(createBody(), request).getStatusCode()).isEqualTo(HttpStatus.OK);

        ObjectNode set = patch();
        set.put("rfqShowSizeToDealers", false);
        assertThat(controller.updateInstrument(1, set, request).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(overrides().rfqShowSizeToDealers()).isFalse();

        ObjectNode other = patch();
        other.put("rfqMinDealers", 2);
        assertThat(controller.updateInstrument(1, other, request).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(overrides().rfqShowSizeToDealers()).as("kept").isFalse();

        ObjectNode clear = patch();
        clear.putNull("rfqShowSizeToDealers");
        assertThat(controller.updateInstrument(1, clear, request).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(overrides().rfqShowSizeToDealers()).isNull();
    }

    @Test
    @DisplayName("PATCH refuses a value that is not a boolean")
    void patchRefusesAValueThatIsNotABoolean() {
        assertThat(controller.createInstrument(createBody(), request).getStatusCode()).isEqualTo(HttpStatus.OK);
        ObjectNode body = patch();
        body.put("rfqShowSizeToDealers", 0);
        ResponseEntity<?> response = controller.updateInstrument(1, body, request);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(reason(response)).isEqualTo(NOT_A_BOOLEAN);
    }
}
