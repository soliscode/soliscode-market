/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin.jmx;

import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jmx.export.annotation.ManagedAttribute;
import org.springframework.jmx.export.annotation.ManagedOperation;
import org.springframework.jmx.export.annotation.ManagedOperationParameter;
import org.springframework.jmx.export.annotation.ManagedOperationParameters;
import org.springframework.jmx.export.annotation.ManagedResource;

import com.soliscode.market.admin.config.JsonValueCoercer;
import com.soliscode.market.api.ConfigKey;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.SystemConfigService;

/// JMX MBean facade for `SystemConfigService`. Feature 031 Phase 6.
///
/// Exposes catalog introspection and string-valued set/reset operations via
/// JMX so operators using legacy JMX tooling (JConsole, jmxterm) can read
/// and modify runtime configuration without an HTTP client.
///
/// Authorization: JMX operations use a fixed `VENUE_OPERATOR` principal named
/// `jmx`. Per-key `ConfigRole` enforcement still applies inside the service.
///
/// Thread safety: all operations delegate to the thread-safe `SystemConfigService`.
@ManagedResource(
        objectName = "com.soliscode.market:type=Config,name=SystemConfigService",
        description = "Runtime configuration service — Feature 031 Phase 6")
public class SystemConfigMBean {

    private static final Logger LOG = LoggerFactory.getLogger(SystemConfigMBean.class);

    private final SystemConfigService systemConfigService;

    /// Creates the MBean with the underlying service.
    ///
    /// @param systemConfigServiceArg the config service to expose
    public SystemConfigMBean(final SystemConfigService systemConfigServiceArg) {
        this.systemConfigService = systemConfigServiceArg;
    }

    /// Returns the number of registered config keys.
    ///
    /// @return catalog size
    @ManagedAttribute(description = "Number of registered config keys")
    public int getCatalogSize() {
        return systemConfigService.catalog().size();
    }

    /// Returns a formatted list of all registered keys and their current values.
    ///
    /// @return one "name=value" line per key, sorted alphabetically
    @ManagedAttribute(description = "All config keys with current values (name=value per line)")
    public String getConfigSnapshot() {
        Collection<ConfigKey<?>> keys = systemConfigService.catalog().all();
        List<String> lines = keys.stream()
                .sorted(Comparator.comparing(ConfigKey::name))
                .map(k -> k.name() + "=" + systemConfigService.get(k)
                         + " [" + k.mutability().name() + "]")
                .toList();
        return String.join("\n", lines);
    }

    /// Returns the current value of the named key as a string, or an error message.
    ///
    /// @param keyName dotted-path key name (e.g. "market.risk.max-order-notional")
    /// @return the current value as string, or an error message
    @ManagedOperation(description = "Get the current value of a config key")
    @ManagedOperationParameters(
            @ManagedOperationParameter(name = "keyName", description = "Dotted-path key name"))
    public String getValue(final String keyName) {
        Optional<ConfigKey<?>> maybeKey = systemConfigService.catalog().find(keyName);
        if (maybeKey.isEmpty()) {
            return "ERROR: unknown key '" + keyName + "'";
        }
        return String.valueOf(systemConfigService.get(maybeKey.get()));
    }

    /// Sets a config key to the given string value. The string is parsed per the key's
    /// declared type. Returns "OK" on success or an error description on failure.
    ///
    /// @param keyName dotted-path key name
    /// @param value   string representation of the new value
    /// @param reason  mandatory non-blank reason for audit
    /// @return "OK" or error message
    @ManagedOperation(description = "Set a config key to a new value")
    @ManagedOperationParameters({
            @ManagedOperationParameter(name = "keyName", description = "Dotted-path key name"),
            @ManagedOperationParameter(name = "value", description = "New value as string"),
            @ManagedOperationParameter(name = "reason", description = "Mandatory reason for audit")
    })
    public String setValue(final String keyName, final String value, final @Nullable String reason) {
        if (reason == null || reason.isBlank()) {
            return "ERROR: reason is mandatory";
        }
        Optional<ConfigKey<?>> maybeKey = systemConfigService.catalog().find(keyName);
        if (maybeKey.isEmpty()) {
            return "ERROR: unknown key '" + keyName + "'";
        }
        ConfigKey<?> cfgKey = maybeKey.get();
        Principal principal = jmxPrincipal();
        try {
            Object typedValue = JsonValueCoercer
                    .coerceFromString(cfgKey.type(), value);
            dispatchSet(cfgKey, typedValue, principal, reason)
                    .get(5, TimeUnit.SECONDS);
            LOG.info("jmx.config.set key={} by=jmx", keyName);
            return "OK";
        } catch (final ExecutionException ex) {
            LOG.warn("jmx.config.set.rejected key={}: {}", keyName, String.valueOf(ex.getCause()));
            return "ERROR: " + String.valueOf(ex.getCause());
        } catch (final TimeoutException ex) {
            return "ERROR: timed out";
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
            return "ERROR: interrupted";
        } catch (final IllegalArgumentException ex) {
            return "ERROR: " + ex.getMessage();
        }
    }

    /// Resets a config key to its default value.
    ///
    /// @param keyName dotted-path key name
    /// @param reason  mandatory non-blank reason for audit
    /// @return "OK" or error message
    @ManagedOperation(description = "Reset a config key to its default value")
    @ManagedOperationParameters({
            @ManagedOperationParameter(name = "keyName", description = "Dotted-path key name"),
            @ManagedOperationParameter(name = "reason", description = "Mandatory reason for audit")
    })
    public String resetValue(final String keyName, final String reason) {
        if (reason == null || reason.isBlank()) {
            return "ERROR: reason is mandatory";
        }
        Optional<ConfigKey<?>> maybeKey = systemConfigService.catalog().find(keyName);
        if (maybeKey.isEmpty()) {
            return "ERROR: unknown key '" + keyName + "'";
        }
        ConfigKey<?> cfgKey = maybeKey.get();
        Principal principal = jmxPrincipal();
        try {
            dispatchReset(cfgKey, principal, reason)
                    .get(5, TimeUnit.SECONDS);
            LOG.info("jmx.config.reset key={} by=jmx", keyName);
            return "OK";
        } catch (final ExecutionException ex) {
            LOG.warn("jmx.config.reset.rejected key={}: {}", keyName, String.valueOf(ex.getCause()));
            return "ERROR: " + String.valueOf(ex.getCause());
        } catch (final TimeoutException ex) {
            return "ERROR: timed out";
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
            return "ERROR: interrupted";
        }
    }

    @SuppressWarnings("unchecked")
    private <T> CompletableFuture<Void> dispatchSet(
            final ConfigKey<?> key, final Object value, final Principal principal, final String reason) {
        return systemConfigService.set((ConfigKey<T>) key, (T) value, principal, reason);
    }

    @SuppressWarnings("unchecked")
    private <T> CompletableFuture<Void> dispatchReset(
            final ConfigKey<?> key, final Principal principal, final String reason) {
        return systemConfigService.reset((ConfigKey<T>) key, principal, reason);
    }

    private static Principal jmxPrincipal() {
        return new Principal("jmx", Set.of("VENUE_OPERATOR"), "jmx:local");
    }
}
