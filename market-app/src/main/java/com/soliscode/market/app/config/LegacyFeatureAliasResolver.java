/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;

/// Bidirectionally projects between the deprecated single-concern
/// toggles (`market.rfq.enabled`, `market.drop-copy.enabled`,
/// `market.market-data.incremental.enabled`,
/// `market.admin.fix.enabled`, `market.admin.rest.enabled`) and the
/// venue feature catalog (`market.features.*`) at the bootstrap phase
/// (Feature 034 R-07).
///
/// **Why an [EnvironmentPostProcessor].** `@ConditionalOnProperty`
/// predicates are evaluated against the [org.springframework.core.env.Environment]
/// at bean-definition time, before any application bean has run. By
/// projecting catalog → legacy at the bootstrap phase, we ensure the
/// existing `@ConditionalOnProperty(name="market.rfq.enabled")`-style
/// predicates continue to work whether the operator wrote the legacy
/// key or the new catalog key. The reverse projection (legacy →
/// catalog) ensures `MarketFeatureSet` resolution sees the legacy key's
/// meaning.
///
/// **Side-effect-free.** Logging is not yet initialised at this phase;
/// this class must not log, throw, or `System.exit`. Conflict detection
/// (legacy=true AND catalog explicitly empty) is performed later by
/// `MarketConfigValidator`, which can log and fail-fast under the
/// application logger.
public final class LegacyFeatureAliasResolver implements EnvironmentPostProcessor {

    /// Property source name used by [#postProcessEnvironment] when adding
    /// the projection map. Public so tests can locate and inspect the
    /// projected values.
    public static final String PROPERTY_SOURCE_NAME = "featureCatalogProjection";

    private static final String LEGACY_RFQ          = "market.rfq.enabled";
    private static final String LEGACY_DROP_COPY    = "market.drop-copy.enabled";
    private static final String LEGACY_INCREMENTAL  = "market.market-data.incremental.enabled";
    private static final String LEGACY_ADMIN_FIX    = "market.admin.fix.enabled";
    private static final String LEGACY_ADMIN_REST   = "market.admin.rest.enabled";

    private static final String CATALOG_QM          = "market.features.quote-management";
    private static final String CATALOG_AUX         = "market.features.auxiliary-channels";
    private static final String CATALOG_MD          = "market.features.market-data";

    /// Constructs the resolver. Spring instantiates it via reflection
    /// when registered in `META-INF/spring.factories`.
    public LegacyFeatureAliasResolver() {}

    @Override
    public void postProcessEnvironment(final ConfigurableEnvironment env, final SpringApplication app) {
        Map<String, Object> projected = new HashMap<>();
        projectLegacyToCatalog(env, projected);
        projectCatalogToLegacy(env, projected);

        if (!projected.isEmpty()) {
            // addFirst so projected keys override any earlier source for
            // the specific keys we set. The original property sources
            // remain in place under us — MarketConfigValidator can still
            // detect contradictions by inspecting them directly.
            env.getPropertySources().addFirst(
                    new MapPropertySource(PROPERTY_SOURCE_NAME, projected));
        }
    }

    /// Legacy → catalog: ensures `MarketFeatureSet` sees the legacy values.
    private static void projectLegacyToCatalog(final ConfigurableEnvironment env,
                                               final Map<String, Object> projected) {
        if (boolProperty(env, LEGACY_RFQ)) {
            addToList(projected, env, CATALOG_QM, "RFQ");
        }
        if (boolProperty(env, LEGACY_DROP_COPY)) {
            addToList(projected, env, CATALOG_AUX, "DROP_COPY");
        }
        if (boolProperty(env, LEGACY_INCREMENTAL)) {
            // Legacy key implies both INCREMENTAL and SNAPSHOT (the legacy
            // code path enabled both). Adding both prevents D-14 from
            // tripping on an otherwise-correct legacy config.
            addToList(projected, env, CATALOG_MD, "SNAPSHOT");
            addToList(projected, env, CATALOG_MD, "INCREMENTAL");
        }
        if (boolProperty(env, LEGACY_ADMIN_FIX)) {
            addToList(projected, env, CATALOG_AUX, "ADMIN_FIX");
        }
        if (boolProperty(env, LEGACY_ADMIN_REST)) {
            addToList(projected, env, CATALOG_AUX, "ADMIN_REST");
        }
    }

    /// Catalog → legacy: keeps `@ConditionalOnProperty` consistent.
    private static void projectCatalogToLegacy(final ConfigurableEnvironment env,
                                               final Map<String, Object> projected) {
        Set<String> qm = listProperty(env, CATALOG_QM);
        projectIfListed(env, projected, qm, "RFQ", LEGACY_RFQ);
        Set<String> aux = listProperty(env, CATALOG_AUX);
        projectIfListed(env, projected, aux, "DROP_COPY", LEGACY_DROP_COPY);
        projectIfListed(env, projected, aux, "ADMIN_FIX", LEGACY_ADMIN_FIX);
        projectIfListed(env, projected, aux, "ADMIN_REST", LEGACY_ADMIN_REST);
        Set<String> md = listProperty(env, CATALOG_MD);
        projectIfListed(env, projected, md, "INCREMENTAL", LEGACY_INCREMENTAL);
    }

    /// Sets `legacyKey=true` when the catalog lists `value`, unless the operator set the legacy key
    /// to `false`.
    private static void projectIfListed(final ConfigurableEnvironment env, final Map<String, Object> projected,
                                        final Set<String> listed, final String value, final String legacyKey) {
        if (listed.contains(value) && !boolPropertyExplicitlyFalse(env, legacyKey)) {
            projected.put(legacyKey, "true");
        }
    }

    /// True if the property is set to a truthy value in any property
    /// source. Treats absent and `false` identically.
    private static boolean boolProperty(final ConfigurableEnvironment env, final String key) {
        Boolean b = env.getProperty(key, Boolean.class);
        return b != null && b;
    }

    /// True if the property is explicitly set to `false` (operator
    /// override that disables the alias projection). Distinguishes
    /// "absent" from "explicit false" so we don't add a `LEGACY=true`
    /// projection on top of an explicit `LEGACY=false` from the operator.
    private static boolean boolPropertyExplicitlyFalse(final ConfigurableEnvironment env, final String key) {
        // Walk property sources in declaration order looking for any
        // source that has the key. The first such source wins per
        // Environment semantics.
        for (final PropertySource<?> ps : env.getPropertySources()) {
            if (ps.containsProperty(key)) {
                Object raw = ps.getProperty(key);
                if (raw == null) {
                    return false;
                }
                String s = raw.toString().trim().toLowerCase(Locale.ROOT);
                return s.equals("false");
            }
        }
        return false;
    }

    /// Returns the current set of values for a list-typed catalog key,
    /// merged with any pending projection of the same key.
    private static Set<String> listProperty(final ConfigurableEnvironment env, final String key) {
        Set<String> out = new LinkedHashSet<>();
        // YAML lists are bound as `key[0]`, `key[1]`, ... at the property
        // source level. Scan for these.
        for (int i = 0; ; i++) {
            String el = env.getProperty(key + "[" + i + "]");
            if (el == null) {
                break;
            }
            out.add(el.trim().toUpperCase(Locale.ROOT));
        }
        return out;
    }

    /// Appends `value` to the projected list-typed key. Multiple calls
    /// accumulate; the projection is built up across both directions
    /// (legacy → catalog) before being installed.
    private static void addToList(final Map<String, Object> projected,
                                  final ConfigurableEnvironment env,
                                  final String key,
                                  final String value) {
        // Read existing values from environment + already-accumulated
        // projection.
        Set<String> existing = new LinkedHashSet<>();
        existing.addAll(listProperty(env, key));
        Object accumulated = projected.get(key);
        if (accumulated instanceof List<?> list) {
            for (final Object o : list) {
                existing.add(o.toString().trim().toUpperCase(Locale.ROOT));
            }
        }
        existing.add(value.toUpperCase(Locale.ROOT));
        // Store as a List<String> so Spring binds it as a list.
        List<String> snapshot = new ArrayList<>(existing);
        projected.put(key, Collections.unmodifiableList(snapshot));

        // Spring's record/EnumSet binder also expects indexed `key[i]`
        // entries when reading from a property source. Provide both so
        // either lookup path yields the same value.
        for (int i = 0; i < snapshot.size(); i++) {
            projected.put(key + "[" + i + "]", snapshot.get(i));
        }
    }
}
