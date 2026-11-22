/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin.instrument;

import java.util.Map;
import java.util.Set;

import jakarta.servlet.http.HttpServletRequest;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import com.soliscode.market.admin.AdminApiKeyFilter;
import com.soliscode.market.api.InstrumentConfigOverrides;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.RfqQuoteLife;
import com.soliscode.market.refdata.InMemoryInstrumentService;

import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0361: `rfqQuoteLife` on `POST` and `PATCH /admin/instruments`: set, kept, cleared, and an unknown
/// quote life answered with 400 naming the values.
@Tag("unit")
class AdminInstrumentRfqQuoteLifeTest {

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
        body.put("reason", "quote life");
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
    void postSetsTheQuoteLife() {
        ObjectNode body = createBody();
        body.put("rfqQuoteLife", "END_AT_CLOSE");
        assertThat(controller.createInstrument(body, request).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(overrides().rfqQuoteLife()).isEqualTo(RfqQuoteLife.END_AT_CLOSE);
    }

    @Test
    void postWithoutItLeavesItToTheGroup() {
        ObjectNode body = createBody();
        body.putNull("rfqQuoteLife");
        assertThat(controller.createInstrument(body, request).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(overrides()).isEqualTo(InstrumentConfigOverrides.NONE);
    }

    @Test
    void postRefusesAnUnknownQuoteLifeOrOneNotAString() {
        ObjectNode body = createBody();
        body.put("rfqQuoteLife", "FOREVER");
        ResponseEntity<?> response = controller.createInstrument(body, request);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(reason(response)).isEqualTo("unknown rfqQuoteLife: FOREVER (PAST_CLOSE or END_AT_CLOSE)");

        ObjectNode number = createBody();
        number.put("rfqQuoteLife", 1);
        assertThat(controller.createInstrument(number, request).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(instruments.findInstrument(1)).isEmpty();
    }

    @Test
    void patchSetsKeepsAndClearsTheQuoteLife() {
        assertThat(controller.createInstrument(createBody(), request).getStatusCode()).isEqualTo(HttpStatus.OK);

        ObjectNode set = patch();
        set.put("rfqQuoteLife", "END_AT_CLOSE");
        assertThat(controller.updateInstrument(1, set, request).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(overrides().rfqQuoteLife()).isEqualTo(RfqQuoteLife.END_AT_CLOSE);

        ObjectNode other = patch();
        other.put("rfqMinDealers", 2);
        assertThat(controller.updateInstrument(1, other, request).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(overrides().rfqQuoteLife()).as("kept").isEqualTo(RfqQuoteLife.END_AT_CLOSE);

        ObjectNode clear = patch();
        clear.putNull("rfqQuoteLife");
        assertThat(controller.updateInstrument(1, clear, request).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(overrides().rfqQuoteLife()).isNull();
    }

    @Test
    void patchRefusesAnUnknownQuoteLife() {
        assertThat(controller.createInstrument(createBody(), request).getStatusCode()).isEqualTo(HttpStatus.OK);
        ObjectNode body = patch();
        body.put("rfqQuoteLife", "past_close");
        ResponseEntity<?> response = controller.updateInstrument(1, body, request);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(reason(response)).startsWith("unknown rfqQuoteLife: past_close");
    }
}
