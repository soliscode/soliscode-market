/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.adminui;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.datasource.spi.CommandCallback;
import com.soliscode.webui.datasource.spi.CommandRequest;
import com.soliscode.webui.datasource.spi.FieldError;
import com.soliscode.webui.datasource.spi.support.SimplePluginContext;
import com.soliscode.webui.datasource.spi.support.VirtualThreadScheduler;
import com.sun.net.httpserver.HttpServer;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0195 — the admin UI's command plugin against a fake venue admin API: routes, the `X-Admin-Key`
/// header, the mandatory reason, and the API's structured error codes handed back to the form.
class AdminCommandPluginTest {

    private final List<Exchange> exchanges = new CopyOnWriteArrayList<>();
    private HttpServer server;
    private AdminCommandPlugin plugin;
    private VirtualThreadScheduler scheduler;
    private int status = 200;
    private String responseBody = "{\"code\":\"OK\",\"message\":\"done\"}";

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            byte[] body = exchange.getRequestBody().readAllBytes();
            exchanges.add(new Exchange(exchange.getRequestMethod(), exchange.getRequestURI().getRawPath(),
                    exchange.getRequestURI().getRawQuery(), exchange.getRequestHeaders().getFirst("X-Admin-Key"),
                    new String(body, StandardCharsets.UTF_8)));
            boolean lookup = "GET".equals(exchange.getRequestMethod());
            String path = exchange.getRequestURI().getPath();
            String answer = !lookup ? responseBody : path.endsWith("/7")
                    ? "{\"instrument\":{\"id\":7,\"symbol\":\"AAPL\"}}"
                    : path.endsWith("/8") ? "{\"instrument\":{\"id\":8}}"
                    : "{\"code\":\"NOT_FOUND\",\"reason\":\"unknown instrument 9\"}";
            byte[] out = answer.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(lookup && answer.contains("NOT_FOUND") ? 404 : lookup ? 200 : status,
                    out.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(out);
            }
        });
        server.start();
        plugin = startPlugin("http://127.0.0.1:" + server.getAddress().getPort() + "/");
    }

    @AfterEach
    void stop() throws Exception {
        plugin.stop();
        scheduler.close();
        server.stop(0);
    }

    @Test
    @DisplayName("an instrument halt is posted to the typed endpoint with the key and reason")
    void anInstrumentHaltIsPostedToTheTypedEndpointWithTheKeyAndReason() {
        Outcome outcome = run("market.instrument.halt", Map.of("instrumentId", 7L, "reason", "news pending"));

        assertThat(outcome.acked).isTrue();
        assertThat(outcome.result).isNotNull();
        assertThat(outcome.result.getString("code")).isEqualTo("OK");
        Exchange sent = only();
        assertThat(sent.method()).isEqualTo("POST");
        assertThat(sent.path()).isEqualTo("/admin/instruments/7/halt");
        assertThat(sent.apiKey()).isEqualTo("secret-key");
        assertThat(sent.body()).isEqualTo("{\"reason\":\"news pending\"}");
    }

    @Test
    @DisplayName("a config set sends the value and path segments are encoded")
    void aConfigSetSendsTheValueAndPathSegmentsAreEncoded() {
        run("market.config.set", Map.of("key", "risk.max order", "value", "250", "reason", "open"));
        run("market.session.remove", Map.of("senderCompId", "VENUE", "targetCompId", "CLIENT/1", "reason", "gone"));

        assertThat(exchanges.get(0).method()).isEqualTo("PUT");
        assertThat(exchanges.get(0).path()).isEqualTo("/admin/config/risk.max%20order");
        assertThat(exchanges.get(0).body()).isEqualTo("{\"value\":\"250\",\"reason\":\"open\"}");
        assertThat(exchanges.get(1).method()).isEqualTo("DELETE");
        assertThat(exchanges.get(1).path()).isEqualTo("/admin/sessions/VENUE/CLIENT%2F1");
    }

    @Test
    @DisplayName("a kill switch carries its reason in the query")
    void aKillSwitchCarriesItsReasonInTheQuery() {
        run("market.kill-switch.firm", Map.of("firmId", 3L, "reason", "runaway algo"));
        run("market.kill-switch.firm.unblock", Map.of("firmId", 3L, "reason", "fixed"));

        assertThat(exchanges.get(0).path()).isEqualTo("/admin/kill-switch/firm/3");
        assertThat(exchanges.get(0).query()).isEqualTo("reason=runaway+algo");
        assertThat(exchanges.get(0).body()).isEmpty();
        assertThat(exchanges.get(1).path()).isEqualTo("/admin/kill-switch/firm/3/unblock");
    }

    @Test
    @DisplayName("a trading state halt looks up the symbol and uses the sequenced route")
    void aTradingStateHaltLooksUpTheSymbolAndUsesTheSequencedRoute() {
        Outcome outcome = run("market.trading.halt", Map.of("instrumentId", 7L, "reason", "news pending"));

        assertThat(outcome.result).isNotNull();
        assertThat(exchanges).hasSize(2);
        assertThat(exchanges.get(0).method()).isEqualTo("GET");
        assertThat(exchanges.get(0).path()).isEqualTo("/admin/instruments/7");
        assertThat(exchanges.get(0).apiKey()).isEqualTo("secret-key");
        assertThat(exchanges.get(1).method()).isEqualTo("POST");
        assertThat(exchanges.get(1).path()).isEqualTo("/admin/instruments/AAPL/halt");
        assertThat(exchanges.get(1).query()).isEqualTo("reason=news+pending");
        assertThat(exchanges.get(1).body()).as("no JSON body: the sequenced, symbol-keyed route").isEmpty();
    }

    @Test
    @DisplayName("a trading state command for an unknown instrument is rejected with the apis code")
    void aTradingStateCommandForAnUnknownInstrumentIsRejectedWithTheApisCode() {
        Outcome outcome = run("market.trading.halt", Map.of("instrumentId", 9L, "reason", "r"));

        assertThat(outcome.code).isEqualTo("NOT_FOUND");
        assertThat(outcome.message).isEqualTo("NOT_FOUND: unknown instrument 9");
        assertThat(exchanges).hasSize(1);
    }

    @Test
    @Tag("unit")
    @DisplayName("a trading state command without an instrument is rejected on the field and never sent")
    void aTradingStateCommandWithoutAnInstrumentIsRejectedOnTheField() {
        Outcome absent = run("market.trading.halt", Map.of("reason", "r"));
        Outcome blank = run("market.trading.halt", Map.of("instrumentId", " ", "reason", "r"));

        assertThat(absent.code).isEqualTo("MISSING_PARAM");
        assertThat(absent.fieldErrors).extracting(FieldError::field).containsExactly("instrumentId");
        assertThat(blank.code).isEqualTo("MISSING_PARAM");
        assertThat(exchanges).isEmpty();
    }

    @Test
    @Tag("unit")
    @DisplayName("a trading state command for an instrument the api answers without a symbol is not sent")
    void aTradingStateCommandForAnInstrumentWithoutASymbolIsNotSent() {
        Outcome outcome = run("market.trading.halt", Map.of("instrumentId", 8L, "reason", "r"));

        assertThat(outcome.code).isNull();
        assertThat(outcome.result).as("the lookup's answer").isNotNull();
        assertThat(exchanges).extracting(Exchange::method).containsExactly("GET");
    }

    @Test
    @Tag("unit")
    @DisplayName("without an api key the lookup and the command carry no key header")
    void withoutAnApiKeyTheLookupAndTheCommandCarryNoKeyHeader() {
        plugin.stop();
        plugin = new AdminCommandPlugin();
        plugin.init(new SimplePluginContext("admin", Map.of(AdminCommandPlugin.ADMIN_REST_BASE_URL,
                "http://127.0.0.1:" + server.getAddress().getPort() + "/"), scheduler));
        plugin.start();

        Outcome outcome = run("market.trading.halt", Map.of("instrumentId", 7L, "reason", "news"));

        assertThat(outcome.result).isNotNull();
        assertThat(exchanges).extracting(Exchange::path)
                .containsExactly("/admin/instruments/7", "/admin/instruments/AAPL/halt");
        assertThat(exchanges).extracting(Exchange::apiKey).containsOnlyNulls();
    }

    @Test
    @DisplayName("a command without a reason is rejected on the field and never sent")
    void aCommandWithoutAReasonIsRejectedOnTheFieldAndNeverSent() {
        Outcome outcome = run("market.instrument.halt", Map.of("instrumentId", 7L, "reason", " "));

        assertThat(outcome.code).isEqualTo("MISSING_REASON");
        assertThat(outcome.fieldErrors).extracting(FieldError::field).containsExactly("reason");
        assertThat(outcome.acked).isFalse();
        assertThat(exchanges).isEmpty();
    }

    @Test
    @DisplayName("the apis structured error code reaches the form")
    void theApisStructuredErrorCodeReachesTheForm() {
        status = 400;
        responseBody = "{\"code\":\"TYPE_MISMATCH\",\"reason\":\"expected a long\"}";
        Outcome typed = run("market.config.set", Map.of("key", "k", "value", "x", "reason", "r"));
        status = 404;
        responseBody = "{\"status\":\"NOT_FOUND\",\"code\":\"3\",\"message\":\"No live session for CompID X\"}";
        Outcome legacy = run("market.kill-switch.session", Map.of("compId", "X", "reason", "r"));

        assertThat(typed.code).isEqualTo("TYPE_MISMATCH");
        assertThat(typed.message).isEqualTo("TYPE_MISMATCH: expected a long");
        assertThat(typed.fieldErrors).extracting(FieldError::field).containsExactly("value");
        assertThat(legacy.code).isEqualTo("NOT_FOUND");
        assertThat(legacy.message).isEqualTo("NOT_FOUND: No live session for CompID X");
    }

    @Test
    @DisplayName("an unknown command a missing path param and an unreachable api are rejected")
    void anUnknownCommandAMissingPathParamAndAnUnreachableApiAreRejected() throws Exception {
        assertThat(run("market.nope", Map.of("reason", "r")).code).isEqualTo("NO_SUCH_COMMAND");
        Outcome missing = run("market.instrument.halt", Map.of("reason", "r"));
        assertThat(missing.code).isEqualTo("MISSING_PARAM");
        assertThat(missing.fieldErrors).extracting(FieldError::field).containsExactly("instrumentId");

        server.stop(0);
        assertThat(run("market.instrument.halt", Map.of("instrumentId", 1L, "reason", "r")).code)
                .isEqualTo("UNAVAILABLE");
    }

    @Test
    @DisplayName("the descriptor is an action only plugin")
    void theDescriptorIsAnActionOnlyPlugin() {
        assertThat(plugin.descriptor().pluginId()).isEqualTo(AdminCommandPlugin.PLUGIN_ID);
        assertThat(plugin.descriptor().servesActions()).isTrue();
        assertThat(plugin.descriptor().servesData()).isFalse();
    }

    // ------------------------------------------------------------------

    private AdminCommandPlugin startPlugin(final String baseUrl) {
        scheduler = new VirtualThreadScheduler();
        AdminCommandPlugin started = new AdminCommandPlugin();
        started.init(new SimplePluginContext("admin", Map.of(AdminCommandPlugin.ADMIN_REST_BASE_URL, baseUrl,
                AdminCommandPlugin.ADMIN_API_KEY, "secret-key"), scheduler));
        started.start();
        return started;
    }

    private Outcome run(final String commandId, final Map<String, Object> params) {
        FieldMap.Builder fields = FieldMap.builder();
        params.forEach((name, value) -> {
            if (value instanceof Long number) {
                fields.int64(name, number);
            } else {
                fields.string(name, value.toString());
            }
        });
        Outcome outcome = new Outcome();
        plugin.execute(new CommandRequest(commandId, UUID.randomUUID(), fields.build(), Map.of(),
                Duration.ofSeconds(5)), outcome);
        return outcome;
    }

    private Exchange only() {
        assertThat(exchanges).hasSize(1);
        return exchanges.get(0);
    }

    private record Exchange(String method, String path, @Nullable String query, @Nullable String apiKey,
            String body) {
    }

    /// Records the callback.
    private static final class Outcome implements CommandCallback {

        private boolean acked;
        private @Nullable FieldMap result;
        private @Nullable String code;
        private @Nullable String message;
        private final List<FieldError> fieldErrors = new ArrayList<>();

        @Override
        public void ack() {
            acked = true;
        }

        @Override
        public void result(final FieldMap payload) {
            result = payload;
        }

        @Override
        public void reject(final String codeArg, final String messageArg, final List<FieldError> errors) {
            code = codeArg;
            message = messageArg;
            fieldErrors.addAll(errors);
        }
    }
}
