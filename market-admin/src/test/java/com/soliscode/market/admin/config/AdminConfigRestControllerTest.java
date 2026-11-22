/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin.config;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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
import com.soliscode.market.api.ConfigKey;
import com.soliscode.market.api.ConfigKeyCatalog;
import com.soliscode.market.api.ConfigRole;
import com.soliscode.market.api.Mutability;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TakesEffect;
import com.soliscode.market.api.Validator;
import com.soliscode.market.refdata.InMemoryConfigProvider;
import com.soliscode.market.refdata.InMemorySystemConfigService;
import com.soliscode.market.session.LimitType;
import com.soliscode.market.session.RiskKeys;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class AdminConfigRestControllerTest {

    private static final ConfigKey<Integer> LIVE_KEY = new ConfigKey<>(
            "test.live.key", Integer.class, 42,
            Mutability.LIVE, TakesEffect.IMMEDIATE,
            ConfigRole.VENUE_OPERATOR, Validator.alwaysValid());

    private static final ConfigKey<Integer> DEFERRED_KEY = new ConfigKey<>(
            "test.deferred.key", Integer.class, 10,
            Mutability.DEFERRED_TO_SCHEDULED_EVENT, TakesEffect.AT_SCHEDULED_EVENT,
            ConfigRole.VENUE_OPERATOR, Validator.alwaysValid());

    private static final ConfigKey<Integer> IMMUTABLE_KEY = new ConfigKey<>(
            "test.immutable.key", Integer.class, 7,
            Mutability.IMMUTABLE, TakesEffect.IMMEDIATE,
            ConfigRole.VENUE_OPERATOR, Validator.alwaysValid());

    private InMemorySystemConfigService configService;
    private SimpleMeterRegistry meterRegistry;
    private AdminConfigRestController controller;

    @BeforeEach
    void setUp() {
        configService = new InMemorySystemConfigService(null,
                catalogOf(LIVE_KEY, DEFERRED_KEY, IMMUTABLE_KEY));
        meterRegistry = new SimpleMeterRegistry();
        controller = new AdminConfigRestController(configService, 100L, meterRegistry);
    }

    // ------------------------------------------------------------------
    // GET /admin/config
    // ------------------------------------------------------------------

    @Test
    @DisplayName("list config returns all registered keys")
    void listConfigReturnsAllRegisteredKeys() {
        ResponseEntity<?> response = controller.listConfig();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) response.getBody();
        assertThat(body).containsKey("keys");
        List<?> keys = (List<?>) body.get("keys");
        assertThat(keys).hasSize(3);
    }

    @Test
    @SuppressWarnings("NullAway")
    @DisplayName("list config entry includes current value and mutability")
    void listConfigEntryIncludesCurrentValueAndMutability() {
        ResponseEntity<?> response = controller.listConfig();

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> keys = (List<Map<String, Object>>)
                ((Map<?, ?>) response.getBody()).get("keys");

        Map<String, Object> entry = keys.stream()
                .filter(e -> "test.live.key".equals(e.get("name")))
                .findFirst().orElseThrow();

        assertThat(entry.get("currentValue")).isEqualTo(42);
        assertThat(entry.get("mutability")).isEqualTo("LIVE");
        assertThat(entry.get("type")).isEqualTo("Integer");
    }

    // ------------------------------------------------------------------
    // GET /admin/config/{key}
    // ------------------------------------------------------------------

    @Test
    @DisplayName("get config known key returns 200 with entry")
    void getConfigKnownKeyReturns200WithEntry() {
        ResponseEntity<?> response = controller.getConfig("test.live.key");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        @SuppressWarnings("unchecked")
        Map<String, Object> entry = (Map<String, Object>) response.getBody();
        assertThat(entry.get("name")).isEqualTo("test.live.key");
        assertThat(entry.get("currentValue")).isEqualTo(42);
    }

    @Test
    @DisplayName("get config unknown key returns 404")
    void getConfigUnknownKeyReturns404() {
        ResponseEntity<?> response = controller.getConfig("no.such.key");

        assertThat(response.getStatusCode().value()).isEqualTo(404);
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) response.getBody();
        assertThat(body.get("code")).isEqualTo("UNKNOWN_KEY");
    }

    // ------------------------------------------------------------------
    // PUT /admin/config/{key} — DEFERRED returns 202
    // ------------------------------------------------------------------

    @Test
    @DisplayName("update config deferred key returns 202")
    void updateConfigDeferredKeyReturns202() {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("value", 99);
        body.put("reason", "deferred test");

        ResponseEntity<?> response = controller.updateConfigTyped(
                "test.deferred.key", body, mockRequest());

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        @SuppressWarnings("unchecked")
        Map<String, Object> rb = (Map<String, Object>) response.getBody();
        assertThat(rb.get("code")).isEqualTo("DEFERRED");
    }

    @Test
    @DisplayName("update config live key returns 200")
    void updateConfigLiveKeyReturns200() {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("value", 100);
        body.put("reason", "live test");

        ResponseEntity<?> response = controller.updateConfigTyped(
                "test.live.key", body, mockRequest());

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        @SuppressWarnings("unchecked")
        Map<String, Object> rb = (Map<String, Object>) response.getBody();
        assertThat(rb.get("code")).isEqualTo("OK");
    }

    @Test
    @DisplayName("update config immutable key returns 422")
    void updateConfigImmutableKeyReturns422() {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("value", 99);
        body.put("reason", "should be rejected");

        ResponseEntity<?> response = controller.updateConfigTyped(
                "test.immutable.key", body, mockRequest());

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        @SuppressWarnings("unchecked")
        Map<String, Object> rb = (Map<String, Object>) response.getBody();
        assertThat(rb.get("code")).isEqualTo("IMMUTABLE");
    }

    // ------------------------------------------------------------------
    // Micrometer counters
    // ------------------------------------------------------------------

    @Test
    @DisplayName("update config success records success counter")
    void updateConfigSuccessRecordsSuccessCounter() {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("value", 55);
        body.put("reason", "metered test");

        controller.updateConfigTyped("test.live.key", body, mockRequest());

        assertCounter("test.live.key", "success", 1.0);
    }

    @Test
    @DisplayName("update config deferred records deferred counter")
    void updateConfigDeferredRecordsDeferredCounter() {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("value", 5);
        body.put("reason", "deferred metered");

        controller.updateConfigTyped("test.deferred.key", body, mockRequest());

        assertCounter("test.deferred.key", "deferred", 1.0);
    }

    @Test
    @DisplayName("update config immutable records immutable counter")
    void updateConfigImmutableRecordsImmutableCounter() {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("value", 99);
        body.put("reason", "immutable test");

        controller.updateConfigTyped("test.immutable.key", body, mockRequest());

        assertCounter("test.immutable.key", "immutable", 1.0);
    }

    @Test
    @DisplayName("delete config success records success counter")
    void deleteConfigSuccessRecordsSuccessCounter() {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("reason", "reset test");

        controller.resetConfigTyped("test.live.key", body, mockRequest());

        assertCounter("test.live.key", "success", 1.0);
    }

    // ------------------------------------------------------------------
    // T-0280: a risk limit turned off and on again
    // ------------------------------------------------------------------

    /// A risk limit can be turned off (0) and on again through the typed API, and a reset turns it
    /// off, even where the process was started with the limit set; a negative value is refused.
    @Test
    @DisplayName("a risk limit is turned off and on again and a reset turns it off")
    void aRiskLimitIsTurnedOffAndOnAgainAndAResetTurnsItOff() {
        InMemoryConfigProvider seeded = new InMemoryConfigProvider();
        seeded.set(LimitType.MAX_ORDER_NOTIONAL.configKey(), 5_000L);
        InMemorySystemConfigService risk = new InMemorySystemConfigService(seeded,
                catalogOf(RiskKeys.MAX_ORDER_NOTIONAL));
        AdminConfigRestController riskController =
                new AdminConfigRestController(risk, 100L, new SimpleMeterRegistry());
        String key = RiskKeys.MAX_ORDER_NOTIONAL.name();
        assertThat(risk.get(RiskKeys.MAX_ORDER_NOTIONAL)).isEqualTo(5_000L);

        assertThat(riskController.updateConfigTyped(key, valueBody(0), mockRequest()).getStatusCode())
                .as("turned off").isEqualTo(HttpStatus.OK);
        assertThat(risk.get(RiskKeys.MAX_ORDER_NOTIONAL)).isEqualTo(RiskKeys.NO_LIMIT);

        assertThat(riskController.updateConfigTyped(key, valueBody(7_000), mockRequest()).getStatusCode())
                .as("on again").isEqualTo(HttpStatus.OK);
        assertThat(risk.get(RiskKeys.MAX_ORDER_NOTIONAL)).isEqualTo(7_000L);

        ObjectNode reset = JsonNodeFactory.instance.objectNode();
        reset.put("reason", "reset");
        assertThat(riskController.resetConfigTyped(key, reset, mockRequest()).getStatusCode())
                .as("reset").isEqualTo(HttpStatus.OK);
        assertThat(risk.get(RiskKeys.MAX_ORDER_NOTIONAL)).isEqualTo(RiskKeys.NO_LIMIT);

        assertThat(riskController.updateConfigTyped(key, valueBody(-1), mockRequest()).getStatusCode()
                .is4xxClientError()).as("negative refused").isTrue();
    }

    private static ObjectNode valueBody(final long value) {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("value", value);
        body.put("reason", "risk limit test");
        return body;
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private void assertCounter(final String key, final String outcome, final double expected) {
        Counter counter = meterRegistry.find("admin.config.mutations")
                .tag("key", key)
                .tag("outcome", outcome)
                .counter();
        assertThat(counter).as("counter[key=%s,outcome=%s]", key, outcome).isNotNull();
        assertThat(counter.count()).isEqualTo(expected);
    }

    private static HttpServletRequest mockRequest() {
        HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
        Principal principal = new Principal("test-operator", Set.of("VENUE_OPERATOR"), "test");
        Mockito.when(request.getAttribute(AdminApiKeyFilter.REQUEST_ATTRIBUTE))
               .thenReturn(principal);
        return request;
    }

    private static ConfigKeyCatalog catalogOf(final ConfigKey<?>... keys) {
        Map<String, ConfigKey<?>> map = new HashMap<>();
        for (final ConfigKey<?> k : keys) {
            map.put(k.name(), k);
        }
        return new ConfigKeyCatalog() {
            @Override public Optional<ConfigKey<?>> find(final String name) {
                return Optional.ofNullable(map.get(name));
            }
            @Override public Collection<ConfigKey<?>> all() {
                return map.values();
            }
        };
    }
}
