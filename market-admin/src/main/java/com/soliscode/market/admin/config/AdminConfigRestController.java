/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin.config;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import jakarta.servlet.http.HttpServletRequest;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.soliscode.market.admin.AdminApiKeyFilter;
import com.soliscode.market.api.ConfigKey;
import com.soliscode.market.api.ConfigValidationException;
import com.soliscode.market.api.Mutability;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.SystemConfigService;

import io.micrometer.core.instrument.MeterRegistry;
import tools.jackson.databind.JsonNode;

/// Typed-key admin REST controller for Feature 031 Phase 2.
///
/// Exposes `PUT /admin/config/{key}` accepting a JSON body
/// `{"value": <typed>, "reason": "..."}` and `DELETE /admin/config/{key}`
/// with JSON body `{"reason": "..."}`. Both resolve the key through
/// `SystemConfigService.catalog()`, parse the value per `key.type()`,
/// then call `set(...)` / `reset(...)`.
///
/// The legacy `PUT /admin/config/{key}?value=X` handler on
/// `AdminRestController` remains for backwards compatibility with
/// pre-Feature-031 callers; the two paths are disambiguated by the
/// `consumes = application/json` attribute here.
///
/// Response codes:
/// - 200 OK — applied
/// - 202 ACCEPTED — accepted but deferred to next scheduled boundary event
/// - 400 BAD_REQUEST — missing reason, malformed body, unknown key,
///   validator rejection (body includes `code` + `reason`)
/// - 403 FORBIDDEN — principal lacks `ConfigKey.requiredRole`
/// - 422 UNPROCESSABLE_ENTITY — key is `Mutability.IMMUTABLE`
/// - 504 GATEWAY_TIMEOUT — broadcast publish did not complete within
///   the configured timeout (Topology B/C only)
///
/// Micrometer: records `admin.config.mutations` tagged by `key` and `outcome`
/// (success, deferred, rejected, immutable, timeout, error).
@RestController
@RequestMapping("/admin")
public class AdminConfigRestController {

    private static final Logger LOG = LoggerFactory.getLogger(
            AdminConfigRestController.class);

    private static final long DEFAULT_TIMEOUT_MS = 5_000L;

    private static final String METRIC_MUTATIONS = "admin.config.mutations";

    private final SystemConfigService systemConfigService;
    private final long timeoutMs;
    private final @Nullable MeterRegistry meterRegistry;

    /// Creates the controller with the given service and default timeout.
    ///
    /// @param systemConfigServiceArg the typed-key service
    public AdminConfigRestController(final SystemConfigService systemConfigServiceArg) {
        this(systemConfigServiceArg, DEFAULT_TIMEOUT_MS, null);
    }

    /// Creates the controller with Micrometer support.
    ///
    /// @param systemConfigServiceArg the typed-key service
    /// @param meterRegistryArg       Micrometer registry for mutation counters
    public AdminConfigRestController(final SystemConfigService systemConfigServiceArg,
                                     final MeterRegistry meterRegistryArg) {
        this(systemConfigServiceArg, DEFAULT_TIMEOUT_MS, meterRegistryArg);
    }

    /// Creates the controller with an overridden timeout (tests).
    ///
    /// @param systemConfigServiceArg the typed-key service
    /// @param timeoutMsArg           wait bound for `set`/`reset` completion
    public AdminConfigRestController(final SystemConfigService systemConfigServiceArg,
                                     final long timeoutMsArg) {
        this(systemConfigServiceArg, timeoutMsArg, null);
    }

    /// Full constructor used by tests and Spring wiring.
    ///
    /// @param systemConfigServiceArg the typed-key service
    /// @param timeoutMsArg           wait bound for `set`/`reset` completion
    /// @param meterRegistryArg       Micrometer registry, or null to disable metrics
    public AdminConfigRestController(final SystemConfigService systemConfigServiceArg,
                                     final long timeoutMsArg,
                                     final @Nullable MeterRegistry meterRegistryArg) {
        this.systemConfigService = systemConfigServiceArg;
        this.timeoutMs = timeoutMsArg;
        this.meterRegistry = meterRegistryArg;
    }

    /// Lists all registered config keys with their current values.
    ///
    /// @return 200 with `{"keys": [{name, type, mutability, takesEffect, requiredRole, currentValue}, ...] }`
    @GetMapping(value = "/config", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> listConfig() {
        List<Map<String, Object>> entries = systemConfigService.catalog().all().stream()
                .sorted(Comparator.comparing(ConfigKey::name))
                .map(this::keyEntry)
                .toList();
        return ResponseEntity.ok(Map.of("keys", entries));
    }

    /// Returns the current value for a single config key.
    ///
    /// @param key the dotted-path key name
    /// @return 200 with `{name, type, mutability, takesEffect, requiredRole, currentValue}`
    ///         or 404 if the key is not registered
    @GetMapping(value = "/config/{key}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> getConfig(final @PathVariable String key) {
        Optional<ConfigKey<?>> maybeKey = systemConfigService.catalog().find(key);
        if (maybeKey.isEmpty()) {
            return ResponseEntity.status(404).body(Map.of(
                    "code", "UNKNOWN_KEY",
                    "reason", "no ConfigKey registered for '" + key + "'"));
        }
        return ResponseEntity.ok(keyEntry(maybeKey.get()));
    }

    private <T> Map<String, Object> keyEntry(final ConfigKey<T> key) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("name", key.name());
        entry.put("type", key.type().getSimpleName());
        entry.put("mutability", key.mutability().name());
        entry.put("takesEffect", key.takesEffect().name());
        entry.put("requiredRole", key.requiredRole().toString());
        entry.put("currentValue", systemConfigService.readCommitted(key)); // T-0195: never ahead of a broadcast
        return entry;
    }

    /// Typed set endpoint — JSON body only.
    ///
    /// @param key     the dotted-path key name
    /// @param body    `{"value": <typed>, "reason": "..."}`
    /// @param request the servlet request (for principal lookup)
    /// @return the structured response
    @PutMapping(
            value = "/config/{key}",
            consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> updateConfigTyped(
            final @PathVariable String key,
            final @RequestBody JsonNode body,
            final HttpServletRequest request) {
        Principal principal = resolvePrincipal(request);
        Optional<ConfigKey<?>> maybeKey = systemConfigService.catalog().find(key);
        if (maybeKey.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of(
                    "code", "UNKNOWN_KEY",
                    "reason", "no ConfigKey registered for '" + key + "'"));
        }
        ConfigKey<?> cfgKey = maybeKey.get();
        if (cfgKey.mutability() == Mutability.IMMUTABLE) {
            recordMutation(cfgKey.name(), "immutable");
            return ResponseEntity.unprocessableEntity().body(Map.of(
                    "code", "IMMUTABLE",
                    "reason", "key " + cfgKey.name() + " is IMMUTABLE — restart required"));
        }
        String reason = body != null && body.hasNonNull("reason")
                ? body.get("reason").asString() : null;
        if (reason == null || reason.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of(
                    "code", "MISSING_REASON",
                    "reason", "reason is mandatory for configuration changes"));
        }
        if (body == null || !body.hasNonNull("value")) {
            return ResponseEntity.badRequest().body(Map.of(
                    "code", "MISSING_VALUE",
                    "reason", "body must include a non-null value"));
        }
        Object typedValue;
        try {
            typedValue = JsonValueCoercer.coerce(cfgKey.type(), body.get("value"));
        } catch (final IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of(
                    "code", "TYPE_MISMATCH",
                    "reason", e.getMessage()));
        }
        return await(
                dispatchSet(cfgKey, typedValue, principal, reason),
                cfgKey.name(),
                cfgKey.mutability());
    }

    /// Typed reset endpoint — JSON body only.
    ///
    /// @param key     the dotted-path key name
    /// @param body    `{"reason": "..."}`
    /// @param request the servlet request (for principal lookup)
    /// @return the structured response
    @DeleteMapping(value = "/config/{key}", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> resetConfigTyped(
            final @PathVariable String key,
            final @RequestBody JsonNode body,
            final HttpServletRequest request) {
        Principal principal = resolvePrincipal(request);
        Optional<ConfigKey<?>> maybeKey = systemConfigService.catalog().find(key);
        if (maybeKey.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of(
                    "code", "UNKNOWN_KEY",
                    "reason", "no ConfigKey registered for '" + key + "'"));
        }
        ConfigKey<?> cfgKey = maybeKey.get();
        if (cfgKey.mutability() == Mutability.IMMUTABLE) {
            recordMutation(cfgKey.name(), "immutable");
            return ResponseEntity.unprocessableEntity().body(Map.of(
                    "code", "IMMUTABLE",
                    "reason", "key " + cfgKey.name() + " is IMMUTABLE — restart required"));
        }
        String reason = body != null && body.hasNonNull("reason")
                ? body.get("reason").asString() : null;
        if (reason == null || reason.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of(
                    "code", "MISSING_REASON",
                    "reason", "reason is mandatory for configuration changes"));
        }
        return await(
                dispatchReset(cfgKey, principal, reason),
                cfgKey.name(),
                cfgKey.mutability());
    }

    // ------------------------------------------------------------------
    // internals
    // ------------------------------------------------------------------

    private Principal resolvePrincipal(final HttpServletRequest request) {
        Object attr = request.getAttribute(AdminApiKeyFilter.REQUEST_ATTRIBUTE);
        if (attr instanceof Principal p) {
            return p;
        }
        // No auth filter configured — treat as an anonymous admin with no
        // roles so the role check rejects any mutation.
        return new Principal("anonymous", Set.of(), "rest:unauthenticated");
    }

    @SuppressWarnings("unchecked")
    private <T> CompletableFuture<Void> dispatchSet(final ConfigKey<?> key, final Object value,
                                                     final Principal principal, final String reason) {
        return systemConfigService.set((ConfigKey<T>) key, (T) value, principal, reason);
    }

    @SuppressWarnings("unchecked")
    private <T> CompletableFuture<Void> dispatchReset(final ConfigKey<?> key,
                                                       final Principal principal,
                                                       final String reason) {
        return systemConfigService.reset((ConfigKey<T>) key, principal, reason);
    }

    private ResponseEntity<?> await(final CompletableFuture<Void> future, final String keyName,
                                    final Mutability mutability) {
        try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS);
            if (mutability == Mutability.DEFERRED_TO_SCHEDULED_EVENT) {
                recordMutation(keyName, "deferred");
                return ResponseEntity.accepted().body(Map.of(
                        "code", "DEFERRED",
                        "key", keyName,
                        "reason", "change queued; takes effect at next scheduled boundary event"));
            }
            recordMutation(keyName, "success");
            return ResponseEntity.ok(Map.of("code", "OK", "key", keyName));
        } catch (final ExecutionException ex) {
            Throwable cause = ex.getCause();
            ResponseEntity<?> response = translateMutationFailure(cause, keyName);
            String outcome = response.getStatusCode().value() == 403 ? "rejected" : "error";
            recordMutation(keyName, outcome);
            return response;
        } catch (final TimeoutException te) {
            LOG.warn("admin.config.timeout key={}", keyName);
            recordMutation(keyName, "timeout");
            return ResponseEntity.status(504).body(Map.of(
                    "code", "TIMEOUT",
                    "reason", "mutation did not complete within "
                            + timeoutMs + "ms"));
        } catch (final InterruptedException ie) {
            Thread.currentThread().interrupt();
            recordMutation(keyName, "interrupted");
            return ResponseEntity.status(503).body(Map.of(
                    "code", "INTERRUPTED",
                    "reason", "request interrupted"));
        }
    }

    private void recordMutation(final String keyName, final String outcome) {
        if (meterRegistry != null) {
            meterRegistry.counter(METRIC_MUTATIONS, "key", keyName, "outcome", outcome).increment();
        }
    }

    private ResponseEntity<?> translateMutationFailure(final @Nullable Throwable cause, final String keyName) {
        if (cause instanceof ConfigValidationException cve) {
            String code = cve.result().code() != null ? cve.result().code() : "INVALID";
            String reason = cve.result().reason() != null ? cve.result().reason() : cve.getMessage();
            return switch (code) {
                case "FORBIDDEN" -> ResponseEntity.status(403).body(
                        Map.of("code", code, "reason", reason, "key", keyName));
                case "IMMUTABLE" -> ResponseEntity.unprocessableEntity().body(
                        Map.of("code", code, "reason", reason, "key", keyName));
                default -> ResponseEntity.badRequest().body(
                        Map.of("code", code, "reason", reason, "key", keyName));
            };
        }
        if (cause instanceof IllegalArgumentException iae) {
            return ResponseEntity.badRequest().body(
                    Map.of("code", "BAD_REQUEST", "reason", iae.getMessage()));
        }
        LOG.error("admin.config.mutation-failed key={}", keyName, cause);
        return ResponseEntity.status(500).body(Map.of(
                "code", "INTERNAL",
                "reason", cause != null ? cause.getMessage() : "unknown error"));
    }
}
