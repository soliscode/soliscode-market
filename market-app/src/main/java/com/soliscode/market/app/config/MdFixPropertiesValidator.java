/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import com.soliscode.market.api.fixmd.spi.PluginManifest;
import com.soliscode.market.marketdata.fixmd.MdFixPluginRegistry;

/// Boot-time cross-validator for `market.md-fix.*` configuration.
///
/// Runs after [MdFixPluginRegistry] has loaded plugins so it can correlate
/// configured dialect mappings against the actual catalogue. Throws
/// `IllegalStateException` on any rule violation, failing application boot per
/// F-038 §9 boot-failure path.
///
/// **Rules enforced:**
///   - **DIA-3** — every `market.md-fix.dialects.<senderCompId>` value MUST
///     reference a `formatId` that is currently loaded by a plugin.
///   - **DIA-7** — no duplicate `senderCompId` (Spring's `Map` binder already
///     dedupes keys; the validator confirms defensively).
///   - **EXT-2** — every overlay plugin's `extendsBase` must resolve to a loaded
///     base. The registry itself enforces this at `start()`; the validator
///     re-checks so configuration errors surface with a single, clear message.
///   - **DIA-1 default** — when `market.md-fix.default-dialect` is non-empty,
///     the named plugin MUST be loaded. Without this, any Logon that would
///     otherwise fall through to the default would fail at runtime with
///     `DIALECT_NOT_LOADED`.
public final class MdFixPropertiesValidator {

    private final MdFixProperties properties;
    private final MdFixPluginRegistry registry;

    /// Creates the validator.
    ///
    /// @param propertiesArg the FIX market-data properties to validate
    /// @param registryArg   the FIX plugin registry resolved formats are checked against
    public MdFixPropertiesValidator(
            final MdFixProperties propertiesArg, final MdFixPluginRegistry registryArg) {
        this.properties = Objects.requireNonNull(propertiesArg, "properties");
        this.registry = Objects.requireNonNull(registryArg, "registry");
    }

    /// Runs all DIA-1 / DIA-3 / DIA-7 / EXT-2 checks. Collects violations and
    /// throws a single `IllegalStateException` listing them all, so an
    /// operator gets the full picture in one boot attempt rather than fixing
    /// errors one at a time.
    public void validate() {
        final List<String> violations = new ArrayList<>();

        validateDialectsReferenceLoadedPlugins(violations);
        validateNoDuplicateSenders(violations);
        validateOverlayBasesLoaded(violations);
        validateDefaultDialectLoaded(violations);

        if (!violations.isEmpty()) {
            throw new IllegalStateException(
                    "market.md-fix configuration invalid:\n  - "
                            + String.join("\n  - ", violations));
        }
    }

    private void validateDialectsReferenceLoadedPlugins(final List<String> violations) {
        final Set<String> loaded = registry.knownFormatIds();
        for (final Map.Entry<String, String> entry : properties.dialects().entrySet()) {
            final String senderCompId = entry.getKey();
            final String formatId = entry.getValue();
            if (!loaded.contains(formatId)) {
                violations.add("DIA-3: dialect '" + senderCompId + "' references unknown formatId '"
                        + formatId + "'; loaded plugins: " + loaded);
            }
        }
    }

    private void validateNoDuplicateSenders(final List<String> violations) {
        final Map<String, String> dialects = properties.dialects();
        if (dialects.size() != dialects.keySet().size()) {
            violations.add("DIA-7: duplicate SenderCompID detected in market.md-fix.dialects");
        }
    }

    private void validateOverlayBasesLoaded(final List<String> violations) {
        final Set<String> loaded = registry.knownFormatIds();
        for (final PluginManifest mf : registry.loadedManifests()) {
            final Optional<String> base = mf.extendsBase();
            if (base.isPresent() && !loaded.contains(base.get())) {
                violations.add("EXT-2: overlay '" + mf.formatId()
                        + "' references base '" + base.get() + "' which is not loaded");
            }
        }
    }

    private void validateDefaultDialectLoaded(final List<String> violations) {
        if (!properties.hasDefaultDialect()) {
            return;
        }
        final String defaultDialect = properties.defaultDialect();
        final Set<String> loaded = registry.knownFormatIds();
        if (!loaded.contains(defaultDialect)) {
            violations.add("default-dialect: '" + defaultDialect
                    + "' references unknown formatId; loaded plugins: " + loaded);
        }
    }
}
