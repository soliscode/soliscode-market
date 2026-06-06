package com.soliscode.market.admin.config;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import jakarta.servlet.http.HttpServletRequest;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.soliscode.market.admin.AdminApiKeyFilter;
import com.soliscode.market.api.ConfigKey;
import com.soliscode.market.api.ConfigKeyCatalog;
import com.soliscode.market.api.ConfigRole;
import com.soliscode.market.api.ConfigValidationException;
import com.soliscode.market.api.Mutability;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.SystemConfigService;
import com.soliscode.market.api.TakesEffect;
import com.soliscode.market.api.ValidationResult;
import com.soliscode.market.api.Validator;
import com.soliscode.market.refdata.InMemorySystemConfigService;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class AdminConfigRestControllerErrorTest {

    private static final ConfigKey<Integer> LIVE_KEY = new ConfigKey<>(
            "test.live.key", Integer.class, 42,
            Mutability.LIVE, TakesEffect.IMMEDIATE,
            ConfigRole.VENUE_OPERATOR, Validator.alwaysValid());

    @SuppressWarnings("NullAway")
    private InMemorySystemConfigService configService;
    @SuppressWarnings("NullAway")
    private AdminConfigRestController controller;

    @BeforeEach
    void setUp() {
        configService = new InMemorySystemConfigService(null, catalogOf(LIVE_KEY));
        controller = new AdminConfigRestController(configService, 100L);
    }

    // ------------------------------------------------------------------
    // PUT /admin/config/{key} — missing reason
    // ------------------------------------------------------------------

    @Test
    void updateConfig_missingReason_returns400() {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("value", 99);

        ResponseEntity<?> response = controller.updateConfigTyped("test.live.key", body, mockRequest());

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        @SuppressWarnings("unchecked")
        Map<String, Object> rb = (Map<String, Object>) response.getBody();
        assertThat(rb.get("code")).isEqualTo("MISSING_REASON");
    }

    @Test
    void updateConfig_blankReason_returns400() {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("value", 99);
        body.put("reason", "   ");

        ResponseEntity<?> response = controller.updateConfigTyped("test.live.key", body, mockRequest());

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        @SuppressWarnings("unchecked")
        Map<String, Object> rb = (Map<String, Object>) response.getBody();
        assertThat(rb.get("code")).isEqualTo("MISSING_REASON");
    }

    @Test
    void updateConfig_unknownKey_returns400() {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("value", 99);
        body.put("reason", "test");

        ResponseEntity<?> response = controller.updateConfigTyped("no.such.key", body, mockRequest());

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        @SuppressWarnings("unchecked")
        Map<String, Object> rb = (Map<String, Object>) response.getBody();
        assertThat(rb.get("code")).isEqualTo("UNKNOWN_KEY");
    }

    @Test
    void updateConfig_typeMismatch_returns400() {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("value", "not-a-number");
        body.put("reason", "test");

        ResponseEntity<?> response = controller.updateConfigTyped("test.live.key", body, mockRequest());

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        @SuppressWarnings("unchecked")
        Map<String, Object> rb = (Map<String, Object>) response.getBody();
        assertThat(rb.get("code")).isEqualTo("TYPE_MISMATCH");
    }

    // ------------------------------------------------------------------
    // PUT — timeout returns 504
    // ------------------------------------------------------------------

    @Test
    void updateConfig_timeout_returns504() {
        SystemConfigService mockSvc = Mockito.mock(SystemConfigService.class);
        ConfigKeyCatalog catalog = catalogOf(LIVE_KEY);
        Mockito.when(mockSvc.catalog()).thenReturn(catalog);
        Mockito.when(mockSvc.set(Mockito.any(), Mockito.any(), Mockito.any(), Mockito.anyString()))
               .thenReturn(new java.util.concurrent.CompletableFuture<>()); // never completes
        AdminConfigRestController c = new AdminConfigRestController(mockSvc, 50L);

        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("value", 99);
        body.put("reason", "timeout test");

        ResponseEntity<?> response = c.updateConfigTyped("test.live.key", body, mockRequest());

        assertThat(response.getStatusCode().value()).isEqualTo(504);
    }

    // ------------------------------------------------------------------
    // PUT — execution exception paths
    // ------------------------------------------------------------------

    @Test
    void updateConfig_validationForbidden_returns403() {
        SystemConfigService mockSvc = Mockito.mock(SystemConfigService.class);
        ConfigKeyCatalog catalog = catalogOf(LIVE_KEY);
        Mockito.when(mockSvc.catalog()).thenReturn(catalog);
        java.util.concurrent.CompletableFuture<Void> failed = new java.util.concurrent.CompletableFuture<>();
        failed.completeExceptionally(
                new ConfigValidationException("test.live.key", ValidationResult.reject("FORBIDDEN", "not allowed")));
        Mockito.when(mockSvc.set(Mockito.any(), Mockito.any(), Mockito.any(), Mockito.anyString()))
               .thenReturn(failed);
        AdminConfigRestController c = new AdminConfigRestController(mockSvc, 100L);

        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("value", 99);
        body.put("reason", "test");

        ResponseEntity<?> response = c.updateConfigTyped("test.live.key", body, mockRequest());

        assertThat(response.getStatusCode().value()).isEqualTo(403);
    }

    @Test
    void updateConfig_validationImmutable_returns422() {
        SystemConfigService mockSvc = Mockito.mock(SystemConfigService.class);
        ConfigKeyCatalog catalog = catalogOf(LIVE_KEY);
        Mockito.when(mockSvc.catalog()).thenReturn(catalog);
        java.util.concurrent.CompletableFuture<Void> failed = new java.util.concurrent.CompletableFuture<>();
        failed.completeExceptionally(
                new ConfigValidationException("test.live.key", ValidationResult.reject("IMMUTABLE", "immutable key")));
        Mockito.when(mockSvc.set(Mockito.any(), Mockito.any(), Mockito.any(), Mockito.anyString()))
               .thenReturn(failed);
        AdminConfigRestController c = new AdminConfigRestController(mockSvc, 100L);

        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("value", 99);
        body.put("reason", "test");

        ResponseEntity<?> response = c.updateConfigTyped("test.live.key", body, mockRequest());

        assertThat(response.getStatusCode().value()).isIn(400, 422);
    }

    @Test
    void updateConfig_illegalArgument_returns400() {
        SystemConfigService mockSvc = Mockito.mock(SystemConfigService.class);
        ConfigKeyCatalog catalog = catalogOf(LIVE_KEY);
        Mockito.when(mockSvc.catalog()).thenReturn(catalog);
        java.util.concurrent.CompletableFuture<Void> failed = new java.util.concurrent.CompletableFuture<>();
        failed.completeExceptionally(new IllegalArgumentException("bad value"));
        Mockito.when(mockSvc.set(Mockito.any(), Mockito.any(), Mockito.any(), Mockito.anyString()))
               .thenReturn(failed);
        AdminConfigRestController c = new AdminConfigRestController(mockSvc, 100L);

        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("value", 99);
        body.put("reason", "test");

        ResponseEntity<?> response = c.updateConfigTyped("test.live.key", body, mockRequest());

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void updateConfig_runtimeException_returns500() {
        SystemConfigService mockSvc = Mockito.mock(SystemConfigService.class);
        ConfigKeyCatalog catalog = catalogOf(LIVE_KEY);
        Mockito.when(mockSvc.catalog()).thenReturn(catalog);
        java.util.concurrent.CompletableFuture<Void> failed = new java.util.concurrent.CompletableFuture<>();
        failed.completeExceptionally(new RuntimeException("unexpected"));
        Mockito.when(mockSvc.set(Mockito.any(), Mockito.any(), Mockito.any(), Mockito.anyString()))
               .thenReturn(failed);
        AdminConfigRestController c = new AdminConfigRestController(mockSvc, 100L);

        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("value", 99);
        body.put("reason", "test");

        ResponseEntity<?> response = c.updateConfigTyped("test.live.key", body, mockRequest());

        assertThat(response.getStatusCode().value()).isEqualTo(500);
    }

    // ------------------------------------------------------------------
    // DELETE /admin/config/{key} — missing reason
    // ------------------------------------------------------------------

    @Test
    void resetConfig_unknownKey_returns400() {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("reason", "test");

        ResponseEntity<?> response = controller.resetConfigTyped("no.such.key", body, mockRequest());

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        @SuppressWarnings("unchecked")
        Map<String, Object> rb = (Map<String, Object>) response.getBody();
        assertThat(rb.get("code")).isEqualTo("UNKNOWN_KEY");
    }

    @Test
    void resetConfig_missingReason_returns400() {
        ObjectNode body = JsonNodeFactory.instance.objectNode();

        ResponseEntity<?> response = controller.resetConfigTyped("test.live.key", body, mockRequest());

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        @SuppressWarnings("unchecked")
        Map<String, Object> rb = (Map<String, Object>) response.getBody();
        assertThat(rb.get("code")).isEqualTo("MISSING_REASON");
    }

    @Test
    void resetConfig_timeout_returns504() {
        SystemConfigService mockSvc = Mockito.mock(SystemConfigService.class);
        ConfigKeyCatalog catalog = catalogOf(LIVE_KEY);
        Mockito.when(mockSvc.catalog()).thenReturn(catalog);
        Mockito.when(mockSvc.reset(Mockito.any(), Mockito.any(), Mockito.anyString()))
               .thenReturn(new java.util.concurrent.CompletableFuture<>());
        AdminConfigRestController c = new AdminConfigRestController(mockSvc, 50L);

        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("reason", "reset");

        ResponseEntity<?> response = c.resetConfigTyped("test.live.key", body, mockRequest());

        assertThat(response.getStatusCode().value()).isEqualTo(504);
    }

    // ------------------------------------------------------------------
    // resolvePrincipal — anonymous fallback
    // ------------------------------------------------------------------

    @Test
    void updateConfig_noAuthAttribute_usesAnonymousPrincipal() {
        HttpServletRequest noAuthRequest = Mockito.mock(HttpServletRequest.class);
        Mockito.when(noAuthRequest.getAttribute(AdminApiKeyFilter.REQUEST_ATTRIBUTE))
               .thenReturn(null);

        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("value", 55);
        body.put("reason", "anonymous test");

        ResponseEntity<?> response = controller.updateConfigTyped("test.live.key", body, noAuthRequest);

        // Anonymous principal has no roles → FORBIDDEN (role check rejects it; no NPE)
        assertThat(response.getStatusCode().value()).isEqualTo(403);
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private static HttpServletRequest mockRequest() {
        HttpServletRequest req = Mockito.mock(HttpServletRequest.class);
        Principal principal = new Principal("test-op", Set.of("VENUE_OPERATOR"), "test");
        Mockito.when(req.getAttribute(AdminApiKeyFilter.REQUEST_ATTRIBUTE)).thenReturn(principal);
        return req;
    }

    private static ConfigKeyCatalog catalogOf(final ConfigKey<?>... keys) {
        Map<String, ConfigKey<?>> map = new HashMap<>();
        for (ConfigKey<?> k : keys) {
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
