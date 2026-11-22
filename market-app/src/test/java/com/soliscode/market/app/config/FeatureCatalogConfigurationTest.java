/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.soliscode.market.api.features.FeatureCategory;
import com.soliscode.market.api.features.MarketDataFeature;
import com.soliscode.market.api.features.MarketFeatureSet;
import com.soliscode.market.api.features.OrderTypeFeature;
import com.soliscode.market.api.features.QuoteFeature;
import com.soliscode.market.api.features.TifFeature;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Tag("unit")
class FeatureCatalogConfigurationTest {

    private final FeatureCatalogConfiguration cfg = new FeatureCatalogConfiguration();

    @Test
    void absentFeaturesBlockYieldsEmptySet() {
        // T-0145: an absent market.features block binds to an all-null
        // FeaturesProperties instance — equivalent to empty().
        MarketFeatureSet set = cfg.marketFeatureSet(FeaturesProperties.empty());
        assertThat(set).isEqualTo(MarketFeatureSet.empty());
    }

    @Test
    void typicalConfigBindsCorrectly() {
        FeaturesProperties f = new FeaturesProperties(
                List.of("LIMIT", "MARKET"),
                List.of("DAY", "IOC"),
                List.of("BUY", "SELL"),
                null, null, null,
                List.of("RFQ"),
                null, null,
                List.of("SNAPSHOT", "INCREMENTAL"),
                null, null, null);
        MarketFeatureSet set = cfg.marketFeatureSet(
                f);
        assertThat(set.supports(OrderTypeFeature.LIMIT)).isTrue();
        assertThat(set.supports(OrderTypeFeature.MARKET)).isTrue();
        assertThat(set.supports(OrderTypeFeature.STOP)).isFalse();
        assertThat(set.supports(TifFeature.DAY)).isTrue();
        assertThat(set.supports(QuoteFeature.RFQ)).isTrue();
        assertThat(set.supports(MarketDataFeature.INCREMENTAL)).isTrue();
    }

    @Test
    void misspeltEnumValueThrowsWithLegalValuesListed() {
        FeaturesProperties f = new FeaturesProperties(
                List.of("LIMITT"),  // typo
                null, null, null, null, null, null, null, null, null, null, null, null);
        assertThatThrownBy(() -> cfg.marketFeatureSet(
                f))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Unknown value 'LIMITT'")
                .hasMessageContaining("market.features.order-types")
                .hasMessageContaining("LIMIT")     // legal value listed
                .hasMessageContaining("STOP_LIMIT");
    }

    @Test
    void valuesAreCaseAndWhitespaceTolerant() {
        FeaturesProperties f = new FeaturesProperties(
                List.of("limit", "  STOP  "),
                null, null, null, null, null, null, null, null, null, null, null, null);
        MarketFeatureSet set = cfg.marketFeatureSet(
                f);
        assertThat(set.supports(OrderTypeFeature.LIMIT)).isTrue();
        assertThat(set.supports(OrderTypeFeature.STOP)).isTrue();
    }

    @Test
    void emptyFeaturesConfigYieldsEmptySet() {
        MarketFeatureSet set = cfg.marketFeatureSet(
                FeaturesProperties.empty());
        assertThat(set).isEqualTo(MarketFeatureSet.empty());
    }

    /// A misspelt value of any category is refused naming that category's settings key.
    @ParameterizedTest
    @CsvSource({
        "ORDER_TYPES, order-types", "TIME_IN_FORCE, time-in-force", "SIDES, sides", "PEG_TYPES, peg-types",
        "EXEC_INST, exec-inst", "MASS_OPERATIONS, mass-operations", "QUOTE_MANAGEMENT, quote-management",
        "CROSS_AND_MULTILEG, cross-and-multileg", "POST_TRADE, post-trade", "MARKET_DATA, market-data",
        "PRE_TRADE, pre-trade", "SESSION_LAYER, session-layer", "AUXILIARY_CHANNELS, auxiliary-channels"})
    void misspeltValueNamesItsCategorysKey(final FeatureCategory category, final String key) {
        assertThatThrownBy(() -> FeatureCatalogConfiguration.parseSet(List.of("NOPE"), TifFeature.class, category))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Unknown value 'NOPE' for market.features." + key + ";");
    }
}
