package com.soliscode.market.admin.instrument;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import jakarta.servlet.http.HttpServletRequest;

import org.junit.jupiter.api.BeforeEach;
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
    void createInstrument_success_returns200() {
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
    void createInstrument_missingReason_returns400() {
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
    void createInstrument_missingIdSymbol_returns400() {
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
    void createInstrument_missingTickLotSize_returns400() {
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
    void createInstrument_missingTradingMode_returns400() {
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
    void createInstrument_invalidTradingMode_returns400() {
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
    void createInstrument_refusesRetiredFieldsAndInexactPrices() {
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
    void aBinaryTick_isCreatedAndPatchedExactly() {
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
    void referenceData_isCreatedShownAndCleared_andInvalidDataIsRefused() {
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
    void updateInstrument_success_returns200() {
        createInstrumentFixture(1, "AAPL");

        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("tick", "0.02");
        body.put("reason", "adjusted");

        ResponseEntity<?> response = controller.updateInstrument(1, body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void updateInstrument_missingReason_returns400() {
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
    void updateInstrument_emptyUpdate_returns400() {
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
    void updateInstrument_invalidTradingMode_returns400() {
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
    void updateInstrument_setsThePriceBasisAndMultiplier_T0289() {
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
    void updateInstrument_unknownPriceBasis_orMultiplierBelowOne_returns400() {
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
    void haltInstrument_success_returns200() {
        createInstrumentFixture(1, "AAPL");
        ObjectNode body = reasonBody("risk");

        ResponseEntity<?> response = controller.haltInstrument(1, body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        @SuppressWarnings("unchecked")
        Map<String, Object> rb = (Map<String, Object>) response.getBody();
        assertThat(rb.get("code")).isEqualTo("OK");
    }

    @Test
    void haltInstrument_missingReason_returns400() {
        createInstrumentFixture(1, "AAPL");
        ObjectNode body = JsonNodeFactory.instance.objectNode();

        ResponseEntity<?> response = controller.haltInstrument(1, body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    // ------------------------------------------------------------------
    // POST /admin/instruments/{id}/resume
    // ------------------------------------------------------------------

    @Test
    void resumeInstrument_success_returns200() {
        createInstrumentFixture(1, "AAPL");
        ObjectNode body = reasonBody("cleared");

        ResponseEntity<?> response = controller.resumeInstrument(1, body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void resumeInstrument_missingReason_returns400() {
        createInstrumentFixture(1, "AAPL");
        ResponseEntity<?> response = controller.resumeInstrument(1,
                JsonNodeFactory.instance.objectNode(), request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    // ------------------------------------------------------------------
    // POST /admin/instruments/{id}/suspend
    // ------------------------------------------------------------------

    @Test
    void suspendInstrument_success_returns200() {
        createInstrumentFixture(1, "AAPL");
        ObjectNode body = reasonBody("risk");

        ResponseEntity<?> response = controller.suspendInstrument(1, body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void suspendInstrument_missingReason_returns400() {
        createInstrumentFixture(1, "AAPL");
        ResponseEntity<?> response = controller.suspendInstrument(1,
                JsonNodeFactory.instance.objectNode(), request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    // ------------------------------------------------------------------
    // POST /admin/instruments/{id}/unsuspend
    // ------------------------------------------------------------------

    @Test
    void unsuspendInstrument_success_returns200() {
        createInstrumentFixture(1, "AAPL");
        // suspend first so unsuspend is valid
        instrumentService.applyInstrumentSuspended(
                instrumentService.findInstrument(1).orElseThrow(), SYSTEM, "setup");
        ObjectNode body = reasonBody("cleared");

        ResponseEntity<?> response = controller.unsuspendInstrument(1, body, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void unsuspendInstrument_missingReason_returns400() {
        createInstrumentFixture(1, "AAPL");
        ResponseEntity<?> response = controller.unsuspendInstrument(1,
                JsonNodeFactory.instance.objectNode(), request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    // ------------------------------------------------------------------
    // Error paths using Mockito service
    // ------------------------------------------------------------------

    @Test
    void haltInstrument_timeout_returns504() {
        InstrumentService mockSvc = Mockito.mock(InstrumentService.class);
        Mockito.when(mockSvc.haltInstrument(Mockito.anyInt(), Mockito.any(), Mockito.anyString()))
               .thenReturn(new CompletableFuture<>()); // never completes
        AdminInstrumentRestController c = new AdminInstrumentRestController(mockSvc, 50L);

        ResponseEntity<?> response = c.haltInstrument(1, reasonBody("risk"), request);

        assertThat(response.getStatusCode().value()).isEqualTo(504);
    }

    @Test
    void createInstrument_forbidden_returns403() {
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
    void createInstrument_conflict_returns409() {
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
    void haltInstrument_notFound_returns404() {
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
    void haltInstrument_internalError_returns500() {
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
    void haltInstrument_invalidArgNotFound_returns404() {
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
    void haltInstrument_invalidArgBadRequest_returns400() {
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
