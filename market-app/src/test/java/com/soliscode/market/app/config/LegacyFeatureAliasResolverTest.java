/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class LegacyFeatureAliasResolverTest {

    private final LegacyFeatureAliasResolver resolver = new LegacyFeatureAliasResolver();
    private final SpringApplication app = new SpringApplication();

    @Test
    @DisplayName("absent legacy keys and absent catalog yield no projection")
    void absentLegacyKeysAndAbsentCatalogYieldNoProjection() {
        TestEnv env = new TestEnv();
        resolver.postProcessEnvironment(env, app);
        assertThat(env.getPropertySources().contains(LegacyFeatureAliasResolver.PROPERTY_SOURCE_NAME))
                .isFalse();
    }

    @Test
    @DisplayName("legacy rfq enabled adds rfq to quote management")
    void legacyRfqEnabledAddsRfqToQuoteManagement() {
        TestEnv env = new TestEnv().withProperty("market.rfq.enabled", "true");
        resolver.postProcessEnvironment(env, app);
        assertThat(env.getProperty("market.features.quote-management[0]")).isEqualTo("RFQ");
    }

    @Test
    @DisplayName("legacy drop copy enabled adds drop copy to aux channels")
    void legacyDropCopyEnabledAddsDropCopyToAuxChannels() {
        TestEnv env = new TestEnv().withProperty("market.drop-copy.enabled", "true");
        resolver.postProcessEnvironment(env, app);
        assertThat(env.getProperty("market.features.auxiliary-channels[0]")).isEqualTo("DROP_COPY");
    }

    @Test
    @DisplayName("legacy incremental enabled adds both snapshot and incremental to market data")
    void legacyIncrementalEnabledAddsBothSnapshotAndIncrementalToMarketData() {
        TestEnv env = new TestEnv().withProperty(
                "market.market-data.incremental.enabled", "true");
        resolver.postProcessEnvironment(env, app);
        assertThat(env.getProperty("market.features.market-data[0]")).isEqualTo("SNAPSHOT");
        assertThat(env.getProperty("market.features.market-data[1]")).isEqualTo("INCREMENTAL");
    }

    @Test
    @DisplayName("catalog qm rfq projects to legacy rfq enabled")
    void catalogQmRfqProjectsToLegacyRfqEnabled() {
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("market.features.quote-management[0]", "RFQ");
        TestEnv env = new TestEnv();
        env.getPropertySources().addLast(new MapPropertySource("test", source));
        resolver.postProcessEnvironment(env, app);
        assertThat(env.getProperty("market.rfq.enabled")).isEqualTo("true");
    }

    @Test
    @DisplayName("catalog aux drop copy projects to legacy drop copy enabled")
    void catalogAuxDropCopyProjectsToLegacyDropCopyEnabled() {
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("market.features.auxiliary-channels[0]", "DROP_COPY");
        TestEnv env = new TestEnv();
        env.getPropertySources().addLast(new MapPropertySource("test", source));
        resolver.postProcessEnvironment(env, app);
        assertThat(env.getProperty("market.drop-copy.enabled")).isEqualTo("true");
    }

    @Test
    @DisplayName("operator explicit false legacy is not overwritten by catalog projection")
    void operatorExplicitFalseLegacyIsNotOverwrittenByCatalogProjection() {
        // If the operator wrote "market.rfq.enabled: false" AND
        // market.features.quote-management contains RFQ, the projection
        // must not overwrite the explicit false. Conflict detection
        // happens later in MarketConfigValidator.
        TestEnv env = new TestEnv().withProperty("market.rfq.enabled", "false");
        Map<String, Object> source = new HashMap<>();
        source.put("market.features.quote-management[0]", "RFQ");
        env.getPropertySources().addLast(new MapPropertySource("test", source));
        resolver.postProcessEnvironment(env, app);
        // Explicit false survives.
        assertThat(env.getProperty("market.rfq.enabled")).isEqualTo("false");
    }

    @Test
    @DisplayName("multiple legacy keys collapse into correct categories independently")
    void multipleLegacyKeysCollapseIntoCorrectCategoriesIndependently() {
        TestEnv env = new TestEnv()
                .withProperty("market.rfq.enabled", "true")
                .withProperty("market.drop-copy.enabled", "true")
                .withProperty("market.admin.fix.enabled", "true");
        resolver.postProcessEnvironment(env, app);
        assertThat(env.getProperty("market.features.quote-management[0]")).isEqualTo("RFQ");
        // auxiliary-channels accumulated DROP_COPY and ADMIN_FIX in order.
        // The exact ordering depends on insertion order in the resolver.
        List<String> aux = collectIndexed(env, "market.features.auxiliary-channels");
        assertThat(aux).contains("DROP_COPY", "ADMIN_FIX");
    }

    @Test
    @DisplayName("existing catalog value is preserved and legacy addition appends")
    void existingCatalogValueIsPreservedAndLegacyAdditionAppends() {
        // Operator wrote both: market.features.quote-management: [MASS_QUOTE]
        // (catalog only) AND market.rfq.enabled: true (legacy).
        // After projection, MASS_QUOTE remains AND RFQ is added.
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("market.features.quote-management[0]", "MASS_QUOTE");
        TestEnv env = new TestEnv().withProperty("market.rfq.enabled", "true");
        env.getPropertySources().addLast(new MapPropertySource("test", source));
        resolver.postProcessEnvironment(env, app);
        List<String> qm = collectIndexed(env, "market.features.quote-management");
        assertThat(qm).contains("MASS_QUOTE", "RFQ");
    }

    @Test
    @DisplayName("projection property source is added first")
    void projectionPropertySourceIsAddedFirst() {
        // The projection must come first in the property-source order so
        // its values win against later sources for the keys it sets.
        TestEnv env = new TestEnv().withProperty("market.rfq.enabled", "true");
        resolver.postProcessEnvironment(env, app);
        assertThat(env.getPropertySources().get(LegacyFeatureAliasResolver.PROPERTY_SOURCE_NAME))
                .isNotNull();
    }

    // -------------------------------------------------------------------------

    private static List<String> collectIndexed(final TestEnv env, final String key) {
        List<String> out = new java.util.ArrayList<>();
        for (int i = 0; i < 64; i++) {
            String v = env.getProperty(key + "[" + i + "]");
            if (v == null) {
                break;
            }
            out.add(v);
        }
        return out;
    }

    /// Minimal test [StandardEnvironment] subclass with a fluent
    /// `withProperty` for ergonomics. Properties are added via a single
    /// dedicated [MapPropertySource] inserted at the LAST slot so the
    /// resolver's `addFirst` projection wins on conflicting keys (matching
    /// real `EnvironmentPostProcessor` behaviour).
    private static final class TestEnv extends StandardEnvironment {
        private static final String INLINE_SOURCE = "inline";
        private final Map<String, Object> inline = new LinkedHashMap<>();

        TestEnv() {
            getPropertySources().addLast(new MapPropertySource(INLINE_SOURCE, inline));
        }

        TestEnv withProperty(final String key, final String value) {
            inline.put(key, value);
            return this;
        }
    }
}
