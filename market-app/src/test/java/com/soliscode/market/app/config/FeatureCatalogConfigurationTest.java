package com.soliscode.market.app.config;

import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.features.MarketDataFeature;
import com.soliscode.market.api.features.MarketFeatureSet;
import com.soliscode.market.api.features.OrderTypeFeature;
import com.soliscode.market.api.features.QuoteFeature;
import com.soliscode.market.api.features.TifFeature;
import com.soliscode.market.app.MarketProperties.FeaturesConfig;
import com.soliscode.market.app.MarketPropertiesStubs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Tag("unit")
class FeatureCatalogConfigurationTest {

    private final FeatureCatalogConfiguration cfg = new FeatureCatalogConfiguration();

    @Test
    void absentFeaturesBlockYieldsEmptySet() {
        MarketFeatureSet set = cfg.marketFeatureSet(
                MarketPropertiesStubs.topologyAWithFeatures(null));
        assertThat(set).isEqualTo(MarketFeatureSet.empty());
    }

    @Test
    void typicalConfigBindsCorrectly() {
        FeaturesConfig f = new FeaturesConfig(
                List.of("LIMIT", "MARKET"),
                List.of("DAY", "IOC"),
                List.of("BUY", "SELL"),
                null, null, null,
                List.of("RFQ"),
                null, null,
                List.of("SNAPSHOT", "INCREMENTAL"),
                null, null, null);
        MarketFeatureSet set = cfg.marketFeatureSet(
                MarketPropertiesStubs.topologyAWithFeatures(f));
        assertThat(set.supports(OrderTypeFeature.LIMIT)).isTrue();
        assertThat(set.supports(OrderTypeFeature.MARKET)).isTrue();
        assertThat(set.supports(OrderTypeFeature.STOP)).isFalse();
        assertThat(set.supports(TifFeature.DAY)).isTrue();
        assertThat(set.supports(QuoteFeature.RFQ)).isTrue();
        assertThat(set.supports(MarketDataFeature.INCREMENTAL)).isTrue();
    }

    @Test
    void misspeltEnumValueThrowsWithLegalValuesListed() {
        FeaturesConfig f = new FeaturesConfig(
                List.of("LIMITT"),  // typo
                null, null, null, null, null, null, null, null, null, null, null, null);
        assertThatThrownBy(() -> cfg.marketFeatureSet(
                MarketPropertiesStubs.topologyAWithFeatures(f)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Unknown value 'LIMITT'")
                .hasMessageContaining("market.features.order-types")
                .hasMessageContaining("LIMIT")     // legal value listed
                .hasMessageContaining("STOP_LIMIT");
    }

    @Test
    void valuesAreCaseAndWhitespaceTolerant() {
        FeaturesConfig f = new FeaturesConfig(
                List.of("limit", "  STOP  "),
                null, null, null, null, null, null, null, null, null, null, null, null);
        MarketFeatureSet set = cfg.marketFeatureSet(
                MarketPropertiesStubs.topologyAWithFeatures(f));
        assertThat(set.supports(OrderTypeFeature.LIMIT)).isTrue();
        assertThat(set.supports(OrderTypeFeature.STOP)).isTrue();
    }

    @Test
    void emptyFeaturesConfigYieldsEmptySet() {
        MarketFeatureSet set = cfg.marketFeatureSet(
                MarketPropertiesStubs.topologyAWithFeatures(FeaturesConfig.empty()));
        assertThat(set).isEqualTo(MarketFeatureSet.empty());
    }
}
