/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.test.TopologyCAdminRelaySystemTest;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelRequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// Topology C port of {@code AdminInstrumentRestSystemTest} (Feature 031 Phase 5).
///
/// Beans are retrieved from the primary context. The FIX client uses
/// {@code ARTIOCCLIENT1/CMARKET} (topology-C Artio CompIDs). The admin HTTP
/// base URL is provided by {@link #adminUrl(String)}.
///
/// T-0131 — transport migrated to Artio.
@Tag("system")
class TopologyCAdminInstrumentRestSystemTest extends TopologyCAdminRelaySystemTest {

    private static final String VALID_KEY = "test-admin-secret-key";
    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final int AAPL_ID = 1;
    private static final Principal ADMIN =
            new Principal("test-admin", Set.of("VENUE_OPERATOR"), "test:phase5");

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(TIMEOUT)
            .build();

    private static InstrumentService instrumentService() {
        return primaryContext().getBean(InstrumentService.class);
    }

    @BeforeEach
    void clearMessages() {
        artioOrderEntryClient.clearCaptured();
    }

    @AfterEach
    void resetAapl() throws Exception {
        instrumentService().resumeInstrument(AAPL_ID, ADMIN, "test-cleanup").get();
        instrumentService().unsuspendInstrument(AAPL_ID, ADMIN, "test-cleanup").get();
    }

    // ------------------------------------------------------------------
    // Create
    // ------------------------------------------------------------------

    @Test
    @DisplayName("create instrument with valid key returns 200 and instrument visible")
    void createInstrumentWithValidKeyReturns200AndInstrumentVisible() throws Exception {
        String body = """
                {"id": 501, "symbol": "TEST501", "tick": "1", "lotSize": 1,
                 "tradingMode": "ORDER", "reason": "phase5 integration test"}
                """;
        HttpResponse<String> response = post("/admin/instruments", body, VALID_KEY);

        assertThat(response.statusCode())
                .as("POST /admin/instruments with valid key should succeed")
                .isEqualTo(200);
        assertThat(response.body()).contains("\"code\":\"OK\"");

        assertThat(instrumentService().findInstrument(501))
                .as("instrument 501 should be visible after REST create")
                .isPresent();
        assertThat(instrumentService().findInstrumentBySymbol("TEST501")).isPresent();
        var created = instrumentService().findInstrument(501).orElseThrow();
        assertThat(created.symbol()).isEqualTo("TEST501");
        assertThat(created.tickSize()).isEqualTo(1_000_000_000L);
        assertThat(created.tradingMode()).isEqualTo(TradingMode.ORDER);
        assertThat(created.halted()).isFalse();
        assertThat(created.suspended()).isFalse();
    }

    @Test
    @DisplayName("create instrument missing reason returns 400")
    void createInstrumentMissingReasonReturns400() throws Exception {
        String body = """
                {"id": 502, "symbol": "TEST502", "tick": "1", "lotSize": 1,
                 "tradingMode": "ORDER"}
                """;
        HttpResponse<String> response = post("/admin/instruments", body, VALID_KEY);

        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(response.body()).contains("MISSING_REASON");
    }

    @Test
    @DisplayName("create instrument missing required field returns 400")
    void createInstrumentMissingRequiredFieldReturns400() throws Exception {
        String body = """
                {"id": 503, "symbol": "TEST503", "lotSize": 1,
                 "tradingMode": "ORDER", "reason": "test"}
                """;
        HttpResponse<String> response = post("/admin/instruments", body, VALID_KEY);

        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(response.body()).contains("MISSING_FIELD");
    }

    // ------------------------------------------------------------------
    // Update
    // ------------------------------------------------------------------

    @Test
    @DisplayName("update instrument partial update preserves other fields")
    void updateInstrumentPartialUpdatePreservesOtherFields() throws Exception {
        assertThat(post("/admin/instruments",
                """
                {"id": 504, "symbol": "UPDT504", "tick": "1", "lotSize": 1,
                 "tradingMode": "ORDER", "reason": "setup"}
                """, VALID_KEY).statusCode()).isEqualTo(200);

        HttpResponse<String> patched = patch("/admin/instruments/504",
                "{\"tradingMode\":\"BOTH\",\"reason\":\"change mode\"}", VALID_KEY);
        assertThat(patched.statusCode()).isEqualTo(200);

        var updated = instrumentService().findInstrument(504).orElseThrow();
        assertThat(updated.tradingMode()).as("trading mode updated").isEqualTo(TradingMode.BOTH);
        assertThat(updated.tickSize()).as("tick size preserved").isEqualTo(1_000_000_000L);
        assertThat(updated.lotSize()).as("lot size preserved").isEqualTo(1L);
    }

    // ------------------------------------------------------------------
    // Halt / resume
    // ------------------------------------------------------------------

    @Test
    @DisplayName("halt instrument rejects new orders")
    void haltInstrumentRejectsNewOrders() throws Exception {
        assertThat(post("/admin/instruments/1/halt",
                "{\"reason\":\"compliance\"}", VALID_KEY).statusCode()).isEqualTo(200);
        assertThat(instrumentService().findInstrument(AAPL_ID).orElseThrow().halted()).isTrue();

        String orderId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("90").build());
        FixView rejected = artioOrderEntryClient.awaitExecReport(orderId, TIMEOUT);

        assertThat(execType(rejected))
                .as("ExecType should be 8 (Rejected) while halted")
                .isEqualTo('8');
        assertThat(stringField(rejected, FixTags.TEXT))
                .as("rejection text should mention halted")
                .containsIgnoringCase("halted");
    }

    @Test
    @DisplayName("resume instrument restores order entry")
    void resumeInstrumentRestoresOrderEntry() throws Exception {
        post("/admin/instruments/1/halt", "{\"reason\":\"halt\"}", VALID_KEY);

        String haltedId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(haltedId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("85").build());
        assertThat(execType(artioOrderEntryClient.awaitExecReport(haltedId, TIMEOUT)))
                .as("ExecType while halted")
                .isEqualTo('8');

        assertThat(post("/admin/instruments/1/resume",
                "{\"reason\":\"cleared\"}", VALID_KEY).statusCode()).isEqualTo(200);
        assertThat(instrumentService().findInstrument(AAPL_ID).orElseThrow().halted()).isFalse();

        String acceptedId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(acceptedId).symbol("AAPL").side('1').orderType('2')
                .quantity("20").price("88").build());
        assertThat(execType(artioOrderEntryClient.awaitExecReport(acceptedId, TIMEOUT)))
                .as("ExecType after resume should be 0 (New)")
                .isEqualTo('0');
    }

    @Test
    @DisplayName("halt instrument allows cancel")
    void haltInstrumentAllowsCancel() throws Exception {
        String restingId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(restingId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("80").build());
        assertThat(execType(artioOrderEntryClient.awaitExecReport(restingId, TIMEOUT)))
                .as("resting order should be acknowledged before halt")
                .isEqualTo('0');

        post("/admin/instruments/1/halt", "{\"reason\":\"compliance\"}", VALID_KEY);

        String cancelId = uniqueId();
        artioOrderEntryClient.send(ArtioOrderCancelRequestBuilder.create()
                .clOrdId(cancelId).origClOrdId(restingId).symbol("AAPL")
                .side('1').build());
        assertThat(execType(artioOrderEntryClient.awaitExecReport(cancelId, TIMEOUT)))
                .as("ExecType for cancel while halted should be 4 (Canceled)")
                .isEqualTo('4');
    }

    // ------------------------------------------------------------------
    // Suspend / unsuspend
    // ------------------------------------------------------------------

    @Test
    @DisplayName("suspend instrument rejects new orders")
    void suspendInstrumentRejectsNewOrders() throws Exception {
        assertThat(post("/admin/instruments/1/suspend",
                "{\"reason\":\"compliance\"}", VALID_KEY).statusCode()).isEqualTo(200);
        assertThat(instrumentService().findInstrument(AAPL_ID).orElseThrow().suspended()).isTrue();

        String orderId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("90").build());
        FixView rejected = artioOrderEntryClient.awaitExecReport(orderId, TIMEOUT);

        assertThat(execType(rejected))
                .as("ExecType should be 8 (Rejected) while suspended")
                .isEqualTo('8');
        assertThat(stringField(rejected, FixTags.TEXT))
                .as("rejection text should mention suspended")
                .containsIgnoringCase("suspended");
    }

    @Test
    @DisplayName("unsuspend instrument restores order entry")
    void unsuspendInstrumentRestoresOrderEntry() throws Exception {
        post("/admin/instruments/1/suspend", "{\"reason\":\"suspend\"}", VALID_KEY);

        String suspendedId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(suspendedId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("85").build());
        assertThat(execType(artioOrderEntryClient.awaitExecReport(suspendedId, TIMEOUT)))
                .as("ExecType while suspended")
                .isEqualTo('8');

        assertThat(post("/admin/instruments/1/unsuspend",
                "{\"reason\":\"cleared\"}", VALID_KEY).statusCode()).isEqualTo(200);
        assertThat(instrumentService().findInstrument(AAPL_ID).orElseThrow().suspended()).isFalse();

        String acceptedId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(acceptedId).symbol("AAPL").side('1').orderType('2')
                .quantity("20").price("88").build());
        assertThat(execType(artioOrderEntryClient.awaitExecReport(acceptedId, TIMEOUT)))
                .as("ExecType after unsuspend should be 0 (New)")
                .isEqualTo('0');
    }

    // ------------------------------------------------------------------
    // Negative cases
    // ------------------------------------------------------------------

    @Test
    @DisplayName("halt unknown instrument returns 404")
    void haltUnknownInstrumentReturns404() throws Exception {
        HttpResponse<String> response = post("/admin/instruments/9999/halt",
                "{\"reason\":\"test\"}", VALID_KEY);

        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(response.body()).contains("NOT_FOUND");
    }

    @Test
    @DisplayName("halt instrument missing reason returns 400")
    void haltInstrumentMissingReasonReturns400() throws Exception {
        HttpResponse<String> response = post("/admin/instruments/1/halt",
                "{}", VALID_KEY);

        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(response.body()).contains("MISSING_REASON");
    }

    @Test
    @DisplayName("update instrument empty body returns 400")
    void updateInstrumentEmptyBodyReturns400() throws Exception {
        HttpResponse<String> response = patch("/admin/instruments/1",
                "{\"reason\":\"no changes\"}", VALID_KEY);

        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(response.body()).contains("EMPTY_UPDATE");
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private HttpResponse<String> post(final String path, final String body, final String apiKey) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(adminUrl(path)))
                .header("Content-Type", "application/json")
                .header("X-Admin-Key", apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .timeout(TIMEOUT)
                .build();
        return http.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> patch(final String path, final String body, final String apiKey) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(adminUrl(path)))
                .header("Content-Type", "application/json")
                .header("X-Admin-Key", apiKey)
                .method("PATCH", HttpRequest.BodyPublishers.ofString(body))
                .timeout(TIMEOUT)
                .build();
        return http.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private static String uniqueId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static char execType(final FixView view) {
        if (!view.isSetField(FixTags.EXEC_TYPE)) {
            throw new AssertionError("ExecType (tag 150) not set on " + view);
        }
        return view.getString(FixTags.EXEC_TYPE).charAt(0);
    }

    private static String stringField(final FixView view, final int tag) {
        return view.isSetField(tag) ? view.getString(tag) : "";
    }
}
