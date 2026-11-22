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

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;

import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.test.AdminRestTopologyASystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelRequestBuilder;



import static org.assertj.core.api.Assertions.assertThat;

/// HTTP-layer integration test for `AdminInstrumentRestController`
/// (Feature 031 Phase 5).
///
/// Boots the Topology A admin-REST profile and drives the instrument
/// CRUD + halt/resume/suspend endpoints via real HTTP requests and
/// verifies:
/// - service-layer effect (instrument visible / halted flag set),
/// - pre-trade enforcement (halted/suspended instrument rejects new orders),
/// - cancel pass-through (cancels are not blocked by service-layer halt),
/// - negative cases (missing reason → 400, unknown id → 404).
class AdminInstrumentRestSystemTest extends AdminRestTopologyASystemTest {

    private static final String VALID_KEY = "test-admin-secret-key";
    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final int AAPL_ID = 1;
    private static final Principal ADMIN =
            new Principal("test-admin", Set.of("VENUE_OPERATOR"), "test:phase5");

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(TIMEOUT)
            .build();

    @Autowired
    private InstrumentService instrumentService;

    @Autowired
    private MarketStateManager marketStateManager;

    @Value("${market.order-entry.port}")
    private int orderEntryPort;

    private ArtioFixTestClient orderEntryClient;

    @BeforeAll
    void startMarketAndClient() {
        marketStateManager.open();
        // T-0131 — direct ArtioFixTestClient construction (not via the base
        // class's additionalArtioOrderEntryClient helper, whose tracker stops
        // clients @AfterEach; this test wants a per-class client lifetime).
        if (autowiredMediaDriver == null) {
            throw new IllegalStateException("MediaDriver missing from context");
        }
        orderEntryClient = new ArtioFixTestClient(
                "localhost", orderEntryPort, "ARTIOACLIENT1", "AMARKET",
                ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                autowiredMediaDriver.aeronDirectoryName());
        orderEntryClient.libraryStreamIds(OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID);
        orderEntryClient.start();
    }

    @AfterAll
    void stopClient() {
        if (orderEntryClient != null) {
            orderEntryClient.stop();
        }
    }

    @BeforeEach
    void clearMessages() {
        orderEntryClient.clearCaptured();
    }

    @AfterEach
    void resetAapl() throws Exception {
        // No-ops if instrument is already in the target state.
        instrumentService.resumeInstrument(AAPL_ID, ADMIN, "test-cleanup").get();
        instrumentService.unsuspendInstrument(AAPL_ID, ADMIN, "test-cleanup").get();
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

        assertThat(instrumentService.findInstrument(501))
                .as("instrument 501 should be visible after REST create")
                .isPresent();
        assertThat(instrumentService.findInstrumentBySymbol("TEST501")).isPresent();
        var created = instrumentService.findInstrument(501).orElseThrow();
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
        // No tick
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

        var updated = instrumentService.findInstrument(504).orElseThrow();
        assertThat(updated.tradingMode())
                .as("trading mode updated")
                .isEqualTo(TradingMode.BOTH);
        assertThat(updated.tickSize())
                .as("tick size preserved across partial update")
                .isEqualTo(1_000_000_000L);
        assertThat(updated.lotSize())
                .as("lot size preserved across partial update")
                .isEqualTo(1L);
    }

    // ------------------------------------------------------------------
    // Halt / resume
    // ------------------------------------------------------------------

    @Test
    @DisplayName("halt instrument rejects new orders")
    void haltInstrumentRejectsNewOrders() throws Exception {
        assertThat(post("/admin/instruments/1/halt",
                "{\"reason\":\"compliance\"}", VALID_KEY).statusCode()).isEqualTo(200);
        assertThat(instrumentService.findInstrument(AAPL_ID).orElseThrow().halted()).isTrue();

        String orderId = uniqueId();
        orderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("90").build());
        FixView rejected = orderEntryClient.awaitExecReport(orderId, TIMEOUT);

        assertThat(getCharField(rejected, 150))
                .as("ExecType should be 8 (Rejected) while halted")
                .isEqualTo('8');
        assertThat(stringField(rejected, 58))
                .as("rejection text should mention halted")
                .containsIgnoringCase("halted");
    }

    @Test
    @DisplayName("resume instrument restores order entry")
    void resumeInstrumentRestoresOrderEntry() throws Exception {
        post("/admin/instruments/1/halt", "{\"reason\":\"halt\"}", VALID_KEY);

        // Confirm halted.
        String haltedId = uniqueId();
        orderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(haltedId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("85").build());
        assertThat(getCharField(orderEntryClient.awaitExecReport(haltedId, TIMEOUT), 150))
                .as("ExecType while halted")
                .isEqualTo('8');

        assertThat(post("/admin/instruments/1/resume",
                "{\"reason\":\"cleared\"}", VALID_KEY).statusCode()).isEqualTo(200);
        assertThat(instrumentService.findInstrument(AAPL_ID).orElseThrow().halted()).isFalse();

        String acceptedId = uniqueId();
        orderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(acceptedId).symbol("AAPL").side('1').orderType('2')
                .quantity("20").price("88").build());
        assertThat(getCharField(orderEntryClient.awaitExecReport(acceptedId, TIMEOUT), 150))
                .as("ExecType after resume should be 0 (New)")
                .isEqualTo('0');
    }

    @Test
    @DisplayName("halt instrument allows cancel")
    void haltInstrumentAllowsCancel() throws Exception {
        // Place a resting order before halting.
        String restingId = uniqueId();
        orderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(restingId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("80").build());
        assertThat(getCharField(orderEntryClient.awaitExecReport(restingId, TIMEOUT), 150))
                .as("resting order should be acknowledged before halt")
                .isEqualTo('0');

        post("/admin/instruments/1/halt", "{\"reason\":\"compliance\"}", VALID_KEY);

        // Cancel of the resting order should succeed even while halted.
        String cancelId = uniqueId();
        orderEntryClient.send(ArtioOrderCancelRequestBuilder.create()
                .clOrdId(cancelId).origClOrdId(restingId).symbol("AAPL")
                .side('1').build());
        assertThat(getCharField(orderEntryClient.awaitExecReport(cancelId, TIMEOUT), 150))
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
        assertThat(instrumentService.findInstrument(AAPL_ID).orElseThrow().suspended()).isTrue();

        String orderId = uniqueId();
        orderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("90").build());
        FixView rejected = orderEntryClient.awaitExecReport(orderId, TIMEOUT);

        assertThat(getCharField(rejected, 150))
                .as("ExecType should be 8 (Rejected) while suspended")
                .isEqualTo('8');
        assertThat(stringField(rejected, 58))
                .as("rejection text should mention suspended")
                .containsIgnoringCase("suspended");
    }

    @Test
    @DisplayName("unsuspend instrument restores order entry")
    void unsuspendInstrumentRestoresOrderEntry() throws Exception {
        post("/admin/instruments/1/suspend", "{\"reason\":\"suspend\"}", VALID_KEY);

        String suspendedId = uniqueId();
        orderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(suspendedId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("85").build());
        assertThat(getCharField(orderEntryClient.awaitExecReport(suspendedId, TIMEOUT), 150))
                .as("ExecType while suspended")
                .isEqualTo('8');

        assertThat(post("/admin/instruments/1/unsuspend",
                "{\"reason\":\"cleared\"}", VALID_KEY).statusCode()).isEqualTo(200);
        assertThat(instrumentService.findInstrument(AAPL_ID).orElseThrow().suspended()).isFalse();

        String acceptedId = uniqueId();
        orderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(acceptedId).symbol("AAPL").side('1').orderType('2')
                .quantity("20").price("88").build());
        assertThat(getCharField(orderEntryClient.awaitExecReport(acceptedId, TIMEOUT), 150))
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

    private String url(final String path) {
        return "http://localhost:" + adminPort + path;
    }

    private HttpResponse<String> post(final String path, final String body, final String apiKey) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url(path)))
                .header("Content-Type", "application/json")
                .header("X-Admin-Key", apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .timeout(TIMEOUT)
                .build();
        return http.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> patch(final String path, final String body, final String apiKey) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url(path)))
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

    private static char getCharField(final FixView msg, final int tag) {
        if (!msg.isSetField(tag)) {
            throw new AssertionError("Field " + tag + " not found in " + msg);
        }
        return msg.getChar(tag);
    }

    private static String stringField(final FixView msg, final int tag) {
        return msg.isSetField(tag) ? msg.getString(tag) : "";
    }
}
