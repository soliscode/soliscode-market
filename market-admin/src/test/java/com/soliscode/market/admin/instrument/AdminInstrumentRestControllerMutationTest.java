/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin.instrument;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import jakarta.servlet.http.HttpServletRequest;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.refdata.InMemoryInstrumentService;

import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class AdminInstrumentRestControllerMutationTest {

    private static final Principal SYSTEM = new Principal("system", Set.of("VENUE_OPERATOR"), null);

    @SuppressWarnings("NullAway")
    private InMemoryInstrumentService instrumentService;
    @SuppressWarnings("NullAway")
    private AdminInstrumentRestController controller;
    @SuppressWarnings("NullAway")
    private HttpServletRequest request;

    @BeforeEach
    void setUp() {
        instrumentService = new InMemoryInstrumentService();
        controller = new AdminInstrumentRestController(instrumentService, 100L);
        request = Mockito.mock(HttpServletRequest.class);
        Principal principal = new Principal("test-op", Set.of("VENUE_OPERATOR"), "test");
        Mockito.when(request.getAttribute(com.soliscode.market.admin.AdminApiKeyFilter.REQUEST_ATTRIBUTE))
               .thenReturn(principal);
    }

    // ------------------------------------------------------------------
    // POST /admin/instruments — createInstrument
    // ------------------------------------------------------------------

    @Test
    @DisplayName("create instrument success returns 200")
    void createInstrumentSuccessReturns200() {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("id", 1);
        body.put("symbol", "AAPL");
        body.put("tick", "0.01");
        body.put("lotSize", 1L);
        body.put("tradingMode", "ORDER");
        body.put("reason", "listing");

        ResponseEntity<?> response = controller.createInstrument(body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        @SuppressWarnings("unchecked")
        Map<String, Object> rb = (Map<String, Object>) response.getBody();
        assertThat(rb.get("code")).isEqualTo("OK");
        assertThat(rb).containsKey("entity");
    }

    @Test
    @DisplayName("create instrument missing reason returns 400")
    void createInstrumentMissingReasonReturns400() {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("id", 1);
        body.put("symbol", "AAPL");
        body.put("tick", "0.01");
        body.put("lotSize", 1L);
        body.put("tradingMode", "ORDER");

        ResponseEntity<?> response = controller.createInstrument(body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        @SuppressWarnings("unchecked")
        Map<String, Object> rb = (Map<String, Object>) response.getBody();
        assertThat(rb.get("code")).isEqualTo("MISSING_REASON");
    }

    @Test
    @DisplayName("create instrument missing id symbol returns 400")
    void createInstrumentMissingIdSymbolReturns400() {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("tick", "0.01");
        body.put("lotSize", 1L);
        body.put("tradingMode", "ORDER");
        body.put("reason", "listing");

        ResponseEntity<?> response = controller.createInstrument(body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        @SuppressWarnings("unchecked")
        Map<String, Object> rb = (Map<String, Object>) response.getBody();
        assertThat(rb.get("code")).isEqualTo("MISSING_FIELD");
    }

    @Test
    @DisplayName("create instrument missing tick lot size returns 400")
    void createInstrumentMissingTickLotSizeReturns400() {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("id", 1);
        body.put("symbol", "AAPL");
        body.put("tradingMode", "ORDER");
        body.put("reason", "listing");

        ResponseEntity<?> response = controller.createInstrument(body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        @SuppressWarnings("unchecked")
        Map<String, Object> rb = (Map<String, Object>) response.getBody();
        assertThat(rb.get("code")).isEqualTo("MISSING_FIELD");
    }

    @Test
    @DisplayName("create instrument missing trading mode returns 400")
    void createInstrumentMissingTradingModeReturns400() {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("id", 1);
        body.put("symbol", "AAPL");
        body.put("tick", "0.01");
        body.put("lotSize", 1L);
        body.put("reason", "listing");

        ResponseEntity<?> response = controller.createInstrument(body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        @SuppressWarnings("unchecked")
        Map<String, Object> rb = (Map<String, Object>) response.getBody();
        assertThat(rb.get("code")).isEqualTo("MISSING_FIELD");
    }

    @Test
    @DisplayName("create instrument invalid trading mode returns 400")
    void createInstrumentInvalidTradingModeReturns400() {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("id", 1);
        body.put("symbol", "AAPL");
        body.put("tick", "0.01");
        body.put("lotSize", 1L);
        body.put("tradingMode", "BOGUS");
        body.put("reason", "listing");

        ResponseEntity<?> response = controller.createInstrument(body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        @SuppressWarnings("unchecked")
        Map<String, Object> rb = (Map<String, Object>) response.getBody();
        assertThat(rb.get("code")).isEqualTo("INVALID");
    }

    /// T-0290 (ADR 046): the retired raw-unit fields, a number, or more decimals than the venue's
    /// 9 are refused with 400, never truncated.
    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("create instrument refuses retired fields and inexact prices")
    void createInstrumentRefusesRetiredFieldsAndInexactPrices() {
        ObjectNode retired = createBody(1, "AAPL");
        retired.put("tickSize", 100L);
        ResponseEntity<?> r1 = controller.createInstrument(retired, request);
        assertThat(r1.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(((Map<String, Object>) r1.getBody()).get("reason").toString()).contains("tickSize");

        ObjectNode number = createBody(1, "AAPL");
        number.put("tick", 0.01);
        assertThat(controller.createInstrument(number, request).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        ObjectNode inexact = createBody(1, "AAPL");
        inexact.put("tick", "0.0000000001");
        ResponseEntity<?> r3 = controller.createInstrument(inexact, request);
        assertThat(r3.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(((Map<String, Object>) r3.getBody()).get("reason").toString()).contains("more than 9 decimals");
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("a binary tick is created and patched exactly")
    void aBinaryTickIsCreatedAndPatchedExactly() {
        ObjectNode body = createBody(1, "UST10Y");
        body.put("tick", "0.00390625");
        body.put("highestPrice", "200");
        assertThat(controller.createInstrument(body, request).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(instrumentService.findInstrument(1).orElseThrow().tickSize()).isEqualTo(3_906_250L);
        assertThat(instrumentService.findInstrument(1).orElseThrow().maxPrice()).isEqualTo(200_000_000_000L);

        ObjectNode patch = reasonBody("finer");
        patch.put("tick", "0.0078125");
        assertThat(controller.updateInstrument(1, patch, request).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(instrumentService.findInstrument(1).orElseThrow().tickSize()).isEqualTo(7_812_500L);
    }

    /// Feature 041 (T-0294): reference data is created, shown on GET, cleared by `null`, and
    /// refused with 400 when invalid.
    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("reference data is created shown and cleared and invalid data is refused")
    void referenceDataIsCreatedShownAndClearedAndInvalidDataIsRefused() {
        ObjectNode body = createBody(7, "UST10Y");
        body.put("tick", "0.00390625");
        ObjectNode ref = body.putObject("reference");
        ref.put("securityType", "TNOTE");
        ref.put("securityId", "91282CJL6");
        ref.put("securityIdSource", "CUSIP");
        ref.put("couponRate", "4.5");
        ref.put("maturityDate", "2033-11-15");
        ref.put("currency", "USD");
        assertThat(controller.createInstrument(body, request).getStatusCode()).isEqualTo(HttpStatus.OK);

        Map<String, Object> shown = (Map<String, Object>) ((Map<String, Object>) controller.getInstrument(7)
                .getBody()).get("instrument");
        assertThat((Map<String, Object>) shown.get("reference")).containsEntry("securityId", "91282CJL6")
                .containsEntry("securityIdSource", "CUSIP").containsEntry("couponRate", "4.5")
                .containsEntry("maturityDate", "2033-11-15").containsEntry("currency", "USD")
                .doesNotContainKey("issueDate");

        ObjectNode bad = reasonBody("bad cusip");
        bad.putObject("reference").put("securityId", "91282CJL7").put("securityIdSource", "CUSIP");
        ResponseEntity<?> refused = controller.updateInstrument(7, bad, request);
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(refused.getBody().toString()).contains("wrong check digit");

        ObjectNode badSource = reasonBody("bad source");
        badSource.putObject("reference").put("securityId", "X").put("securityIdSource", "TICKER");
        assertThat(controller.updateInstrument(7, badSource, request).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);

        ObjectNode clear = reasonBody("delist reference");
        clear.putNull("reference");
        assertThat(controller.updateInstrument(7, clear, request).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(instrumentService.findInstrument(7).orElseThrow().reference().isEmpty()).isTrue();
    }

    // ------------------------------------------------------------------
    // PATCH /admin/instruments/{id} — updateInstrument
    // ------------------------------------------------------------------

    @Test
    @DisplayName("update instrument success returns 200")
    void updateInstrumentSuccessReturns200() {
        createInstrumentFixture(1, "AAPL");

        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("tick", "0.02");
        body.put("reason", "adjusted");

        ResponseEntity<?> response = controller.updateInstrument(1, body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("update instrument missing reason returns 400")
    void updateInstrumentMissingReasonReturns400() {
        createInstrumentFixture(1, "AAPL");

        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("tick", "0.02");

        ResponseEntity<?> response = controller.updateInstrument(1, body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        @SuppressWarnings("unchecked")
        Map<String, Object> rb = (Map<String, Object>) response.getBody();
        assertThat(rb.get("code")).isEqualTo("MISSING_REASON");
    }

    @Test
    @DisplayName("update instrument empty update returns 400")
    void updateInstrumentEmptyUpdateReturns400() {
        createInstrumentFixture(1, "AAPL");

        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("reason", "no actual changes");

        ResponseEntity<?> response = controller.updateInstrument(1, body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        @SuppressWarnings("unchecked")
        Map<String, Object> rb = (Map<String, Object>) response.getBody();
        assertThat(rb.get("code")).isEqualTo("EMPTY_UPDATE");
    }

    @Test
    @DisplayName("update instrument invalid trading mode returns 400")
    void updateInstrumentInvalidTradingModeReturns400() {
        createInstrumentFixture(1, "AAPL");

        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("tradingMode", "BOGUS");
        body.put("reason", "switch");

        ResponseEntity<?> response = controller.updateInstrument(1, body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        @SuppressWarnings("unchecked")
        Map<String, Object> rb = (Map<String, Object>) response.getBody();
        assertThat(rb.get("code")).isEqualTo("INVALID");
    }

    @Test
    @DisplayName("update instrument sets the price basis and multiplier T0289")
    void updateInstrumentSetsThePriceBasisAndMultiplierT0289() {
        createInstrumentFixture(1, "UST10Y");

        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("priceBasis", "PERCENT_OF_PAR");
        body.put("contractMultiplier", 1L);
        body.put("reason", "a Treasury");

        ResponseEntity<?> response = controller.updateInstrument(1, body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        var overrides = instrumentService.findInstrument(1).orElseThrow().configOverrides();
        assertThat(overrides.priceBasis()).isEqualTo(com.soliscode.market.api.PriceBasis.PERCENT_OF_PAR);
        assertThat(overrides.contractMultiplier()).isEqualTo(1L);
    }

    @Test
    @DisplayName("update instrument unknown price basis or multiplier below one returns 400")
    void updateInstrumentUnknownPriceBasisOrMultiplierBelowOneReturns400() {
        createInstrumentFixture(1, "UST10Y");

        ObjectNode unknown = JsonNodeFactory.instance.objectNode();
        unknown.put("priceBasis", "PER_BOND");
        unknown.put("reason", "typo");
        ResponseEntity<?> response = controller.updateInstrument(1, unknown, request);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        ObjectNode zero = JsonNodeFactory.instance.objectNode();
        zero.put("contractMultiplier", 0L);
        zero.put("reason", "zero");
        assertThat(controller.updateInstrument(1, zero, request).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    // ------------------------------------------------------------------
    // POST /admin/instruments/{id}/halt
    // ------------------------------------------------------------------

    @Test
    @DisplayName("halt instrument success returns 200")
    void haltInstrumentSuccessReturns200() {
        createInstrumentFixture(1, "AAPL");
        ObjectNode body = reasonBody("risk");

        ResponseEntity<?> response = controller.haltInstrument(1, body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        @SuppressWarnings("unchecked")
        Map<String, Object> rb = (Map<String, Object>) response.getBody();
        assertThat(rb.get("code")).isEqualTo("OK");
    }

    @Test
    @DisplayName("halt instrument missing reason returns 400")
    void haltInstrumentMissingReasonReturns400() {
        createInstrumentFixture(1, "AAPL");
        ObjectNode body = JsonNodeFactory.instance.objectNode();

        ResponseEntity<?> response = controller.haltInstrument(1, body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    // ------------------------------------------------------------------
    // POST /admin/instruments/{id}/resume
    // ------------------------------------------------------------------

    @Test
    @DisplayName("resume instrument success returns 200")
    void resumeInstrumentSuccessReturns200() {
        createInstrumentFixture(1, "AAPL");
        ObjectNode body = reasonBody("cleared");

        ResponseEntity<?> response = controller.resumeInstrument(1, body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("resume instrument missing reason returns 400")
    void resumeInstrumentMissingReasonReturns400() {
        createInstrumentFixture(1, "AAPL");
        ResponseEntity<?> response = controller.resumeInstrument(1,
                JsonNodeFactory.instance.objectNode(), request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    // ------------------------------------------------------------------
    // POST /admin/instruments/{id}/suspend
    // ------------------------------------------------------------------

    @Test
    @DisplayName("suspend instrument success returns 200")
    void suspendInstrumentSuccessReturns200() {
        createInstrumentFixture(1, "AAPL");
        ObjectNode body = reasonBody("risk");

        ResponseEntity<?> response = controller.suspendInstrument(1, body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("suspend instrument missing reason returns 400")
    void suspendInstrumentMissingReasonReturns400() {
        createInstrumentFixture(1, "AAPL");
        ResponseEntity<?> response = controller.suspendInstrument(1,
                JsonNodeFactory.instance.objectNode(), request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    // ------------------------------------------------------------------
    // POST /admin/instruments/{id}/unsuspend
    // ------------------------------------------------------------------

    @Test
    @DisplayName("unsuspend instrument success returns 200")
    void unsuspendInstrumentSuccessReturns200() {
        createInstrumentFixture(1, "AAPL");
        // suspend first so unsuspend is valid
        instrumentService.applyInstrumentSuspended(
                instrumentService.findInstrument(1).orElseThrow(), SYSTEM, "setup");
        ObjectNode body = reasonBody("cleared");

        ResponseEntity<?> response = controller.unsuspendInstrument(1, body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("unsuspend instrument missing reason returns 400")
    void unsuspendInstrumentMissingReasonReturns400() {
        createInstrumentFixture(1, "AAPL");
        ResponseEntity<?> response = controller.unsuspendInstrument(1,
                JsonNodeFactory.instance.objectNode(), request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    // ------------------------------------------------------------------
    // Error paths using Mockito service
    // ------------------------------------------------------------------

    @Test
    @DisplayName("halt instrument timeout returns 504")
    void haltInstrumentTimeoutReturns504() {
        InstrumentService mockSvc = Mockito.mock(InstrumentService.class);
        Mockito.when(mockSvc.haltInstrument(Mockito.anyInt(), Mockito.any(), Mockito.anyString()))
               .thenReturn(new CompletableFuture<>()); // never completes
        AdminInstrumentRestController c = new AdminInstrumentRestController(mockSvc, 50L);

        ResponseEntity<?> response = c.haltInstrument(1, reasonBody("risk"), request);

        assertThat(response.getStatusCode().value()).isEqualTo(504);
    }

    @Test
    @DisplayName("create instrument forbidden returns 403")
    void createInstrumentForbiddenReturns403() {
        InstrumentService mockSvc = Mockito.mock(InstrumentService.class);
        CompletableFuture<Instrument> failed = new CompletableFuture<>();
        failed.completeExceptionally(
                new IllegalStateException("principal lacks required role"));
        Mockito.when(mockSvc.createInstrument(Mockito.any(), Mockito.any(), Mockito.anyString()))
               .thenReturn(failed);
        AdminInstrumentRestController c = new AdminInstrumentRestController(mockSvc, 100L);

        ObjectNode body = createBody(1, "AAPL");
        ResponseEntity<?> response = c.createInstrument(body, request);

        assertThat(response.getStatusCode().value()).isEqualTo(403);
    }

    @Test
    @DisplayName("create instrument conflict returns 409")
    void createInstrumentConflictReturns409() {
        InstrumentService mockSvc = Mockito.mock(InstrumentService.class);
        CompletableFuture<Instrument> failed = new CompletableFuture<>();
        failed.completeExceptionally(new IllegalStateException("duplicate instrument id"));
        Mockito.when(mockSvc.createInstrument(Mockito.any(), Mockito.any(), Mockito.anyString()))
               .thenReturn(failed);
        AdminInstrumentRestController c = new AdminInstrumentRestController(mockSvc, 100L);

        ResponseEntity<?> response = c.createInstrument(createBody(1, "AAPL"), request);

        assertThat(response.getStatusCode().value()).isEqualTo(409);
    }

    @Test
    @DisplayName("halt instrument not found returns 404")
    void haltInstrumentNotFoundReturns404() {
        InstrumentService mockSvc = Mockito.mock(InstrumentService.class);
        CompletableFuture<Void> failed = new CompletableFuture<>();
        failed.completeExceptionally(new IllegalArgumentException("unknown instrument 1"));
        Mockito.when(mockSvc.haltInstrument(Mockito.anyInt(), Mockito.any(), Mockito.anyString()))
               .thenReturn(failed);
        AdminInstrumentRestController c = new AdminInstrumentRestController(mockSvc, 100L);

        ResponseEntity<?> response = c.haltInstrument(1, reasonBody("risk"), request);

        assertThat(response.getStatusCode().value()).isEqualTo(404);
    }

    @Test
    @DisplayName("halt instrument internal error returns 500")
    void haltInstrumentInternalErrorReturns500() {
        InstrumentService mockSvc = Mockito.mock(InstrumentService.class);
        CompletableFuture<Void> failed = new CompletableFuture<>();
        failed.completeExceptionally(new RuntimeException("unexpected error"));
        Mockito.when(mockSvc.haltInstrument(Mockito.anyInt(), Mockito.any(), Mockito.anyString()))
               .thenReturn(failed);
        AdminInstrumentRestController c = new AdminInstrumentRestController(mockSvc, 100L);

        ResponseEntity<?> response = c.haltInstrument(1, reasonBody("risk"), request);

        assertThat(response.getStatusCode().value()).isEqualTo(500);
    }

    @Test
    @DisplayName("halt instrument invalid arg not found returns 404")
    void haltInstrumentInvalidArgNotFoundReturns404() {
        InstrumentService mockSvc = Mockito.mock(InstrumentService.class);
        CompletableFuture<Void> failed = new CompletableFuture<>();
        failed.completeExceptionally(new IllegalArgumentException("unknown instrument 999"));
        Mockito.when(mockSvc.haltInstrument(Mockito.anyInt(), Mockito.any(), Mockito.anyString()))
               .thenReturn(failed);
        AdminInstrumentRestController c = new AdminInstrumentRestController(mockSvc, 100L);

        ResponseEntity<?> response = c.haltInstrument(999, reasonBody("risk"), request);

        assertThat(response.getStatusCode().value()).isEqualTo(404);
    }

    @Test
    @DisplayName("halt instrument invalid arg bad request returns 400")
    void haltInstrumentInvalidArgBadRequestReturns400() {
        InstrumentService mockSvc = Mockito.mock(InstrumentService.class);
        CompletableFuture<Void> failed = new CompletableFuture<>();
        failed.completeExceptionally(new IllegalArgumentException("bad value"));
        Mockito.when(mockSvc.haltInstrument(Mockito.anyInt(), Mockito.any(), Mockito.anyString()))
               .thenReturn(failed);
        AdminInstrumentRestController c = new AdminInstrumentRestController(mockSvc, 100L);

        ResponseEntity<?> response = c.haltInstrument(1, reasonBody("risk"), request);

        assertThat(response.getStatusCode().value()).isEqualTo(400);
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private void createInstrumentFixture(final int id, final String symbol) {
        instrumentService.applyInstrumentCreated(
                new Instrument(id, symbol, 100L, 0L, 0L, 1L, 0L,
                        TradingMode.ORDER, 0L, 0L, false, null, 0, 0L,
                        false, false, "DEFAULT", 0L, 0L),
                SYSTEM);
    }

    private static ObjectNode reasonBody(final String reason) {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("reason", reason);
        return body;
    }

    @SuppressWarnings("NullAway")
    private static ObjectNode createBody(final int id, final String symbol) {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("id", id);
        body.put("symbol", symbol);
        body.put("tick", "0.01");
        body.put("lotSize", 1L);
        body.put("tradingMode", "ORDER");
        body.put("reason", "create");
        return body;
    }
}
