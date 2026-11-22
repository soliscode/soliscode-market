/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin.instrument;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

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

/// T-0358: `rfqMinQuoteSize` on `POST` and `PATCH /admin/instruments`: set, kept, cleared, and a value that
/// is not a whole number, 0 or more, answered with 400.
@Tag("unit")
class AdminInstrumentRfqMinQuoteSizeTest {

    private static final String NOT_A_MIN_QUOTE_SIZE = "rfqMinQuoteSize must be a whole number, 0 or more, or null";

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
        body.put("reason", "minimum");
        return body;
    }

    private InstrumentConfigOverrides overrides() {
        return instruments.findInstrument(1).orElseThrow().configOverrides();
    }

    @SuppressWarnings("unchecked")
    private static String reason(final ResponseEntity<?> response) {
        return String.valueOf(((Map<String, Object>) response.getBody()).get("reason"));
    }

    private static List<Consumer<ObjectNode>> badValues() {
        return List.of(
                b -> b.put("rfqMinQuoteSize", -1),
                b -> b.put("rfqMinQuoteSize", 2.5),
                b -> b.put("rfqMinQuoteSize", 100.0),
                b -> b.put("rfqMinQuoteSize", "100"),
                b -> b.put("rfqMinQuoteSize", true),
                b -> b.put("rfqMinQuoteSize", BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.ONE)));
    }

    @Test
    @DisplayName("POST sets the minimum, 0 included")
    void postSetsTheMinimum() {
        ObjectNode body = createBody();
        body.put("rfqMinQuoteSize", 500L);
        assertThat(controller.createInstrument(body, request).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(overrides().rfqMinQuoteSize()).isEqualTo(500L);

        ObjectNode zero = createBody();
        zero.put("id", 2);
        zero.put("symbol", "UST30Y");
        zero.put("rfqMinQuoteSize", 0);
        assertThat(controller.createInstrument(zero, request).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(instruments.findInstrument(2).orElseThrow().configOverrides().rfqMinQuoteSize()).isZero();
    }

    @Test
    @DisplayName("POST without it leaves it to the group")
    void postWithoutItLeavesItToTheGroup() {
        ObjectNode body = createBody();
        body.putNull("rfqMinQuoteSize");
        assertThat(controller.createInstrument(body, request).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(overrides()).isEqualTo(InstrumentConfigOverrides.NONE);
    }

    @Test
    @DisplayName("POST refuses a negative, fractional or non-number value")
    void postRefusesAValueThatIsNotAWholeNumber() {
        for (final Consumer<ObjectNode> bad : badValues()) {
            ObjectNode body = createBody();
            bad.accept(body);
            ResponseEntity<?> response = controller.createInstrument(body, request);
            assertThat(response.getStatusCode()).as(body.toString()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(reason(response)).isEqualTo(NOT_A_MIN_QUOTE_SIZE);
            assertThat(instruments.findInstrument(1)).isEmpty();
        }
    }

    @Test
    @DisplayName("PATCH sets keeps and clears the minimum")
    void patchSetsKeepsAndClearsTheMinimum() {
        assertThat(controller.createInstrument(createBody(), request).getStatusCode()).isEqualTo(HttpStatus.OK);

        ObjectNode set = patch();
        set.put("rfqMinQuoteSize", 250);
        assertThat(controller.updateInstrument(1, set, request).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(overrides().rfqMinQuoteSize()).isEqualTo(250L);

        ObjectNode other = patch();
        other.put("rfqMinDealers", 2);
        assertThat(controller.updateInstrument(1, other, request).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(overrides().rfqMinQuoteSize()).as("kept").isEqualTo(250L);

        ObjectNode clear = patch();
        clear.putNull("rfqMinQuoteSize");
        assertThat(controller.updateInstrument(1, clear, request).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(overrides().rfqMinQuoteSize()).isNull();
    }

    @Test
    @DisplayName("PATCH refuses a negative, fractional or non-number value")
    void patchRefusesAValueThatIsNotAWholeNumber() {
        assertThat(controller.createInstrument(createBody(), request).getStatusCode()).isEqualTo(HttpStatus.OK);
        ObjectNode set = patch();
        set.put("rfqMinQuoteSize", 40);
        assertThat(controller.updateInstrument(1, set, request).getStatusCode()).isEqualTo(HttpStatus.OK);
        for (final Consumer<ObjectNode> bad : badValues()) {
            ObjectNode body = patch();
            bad.accept(body);
            ResponseEntity<?> response = controller.updateInstrument(1, body, request);
            assertThat(response.getStatusCode()).as(body.toString()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(reason(response)).isEqualTo(NOT_A_MIN_QUOTE_SIZE);
        }
        assertThat(overrides().rfqMinQuoteSize()).as("unchanged").isEqualTo(40L);
    }
}
