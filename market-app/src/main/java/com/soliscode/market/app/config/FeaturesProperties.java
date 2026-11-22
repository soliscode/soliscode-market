/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.List;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/// `market.features.*` — Feature 034 venue feature catalog (T-0145 —
/// formerly the `MarketProperties.FeaturesConfig` nested record). Each
/// field is a YAML list of SCREAMING_SNAKE_CASE enum constant names from
/// the corresponding `com.soliscode.market.api.features.*Feature` enum.
/// Default per category is empty (feature off).
///
/// Converted to an immutable `MarketFeatureSet` by
/// `FeatureCatalogConfiguration`. The `FeatureSetValidator` runs the
/// dependency-rule table against the resolved set in
/// `MarketConfigValidator`.
///
/// `@ConstructorBinding` is mandatory per the project's nested-record
/// landmine — see auto-memory note `feedback_record_constructor_binding.md`
/// and [framework-patterns.md] for the reasoning.
///
/// @param orderTypes        enabled values from `OrderTypeFeature`
/// @param timeInForce       enabled values from `TifFeature`
/// @param sides             enabled values from `SideFeature`
/// @param pegTypes          enabled values from `PegTypeFeature`
/// @param execInst          enabled values from `ExecInstFeature`
/// @param massOperations    enabled values from `MassOpFeature`
/// @param quoteManagement   enabled values from `QuoteFeature`
/// @param crossAndMultileg  enabled values from `CrossMultilegFeature`
/// @param postTrade         enabled values from `PostTradeFeature`
/// @param marketData        enabled values from `MarketDataFeature`
/// @param preTrade          enabled values from `PreTradeFeature`
/// @param sessionLayer      enabled values from `SessionLayerFeature`
/// @param auxiliaryChannels enabled values from `AuxChannelFeature`
@ConfigurationProperties(prefix = "market.features")
public record FeaturesProperties(
        @Nullable List<String> orderTypes,
        @Nullable List<String> timeInForce,
        @Nullable List<String> sides,
        @Nullable List<String> pegTypes,
        @Nullable List<String> execInst,
        @Nullable List<String> massOperations,
        @Nullable List<String> quoteManagement,
        @Nullable List<String> crossAndMultileg,
        @Nullable List<String> postTrade,
        @Nullable List<String> marketData,
        @Nullable List<String> preTrade,
        @Nullable List<String> sessionLayer,
        @Nullable List<String> auxiliaryChannels
) {

    /// Canonical constructor. `@ConstructorBinding` is required because
    /// the record declares a convenience zero-arg factory below; without
    /// the annotation Spring's record binding silently produces null for
    /// every field. See auto-memory `feedback_record_constructor_binding.md`.
    @ConstructorBinding
    public FeaturesProperties {}

    /// Returns a `FeaturesProperties` whose every category is null (i.e.
    /// the platform's default-disabled state). Useful for tests and as
    /// the fallback when `market.features` is absent from YAML.
    ///
    /// @return an empty (all-null) features config
    public static FeaturesProperties empty() {
        return new FeaturesProperties(
                null, null, null, null, null,
                null, null, null, null, null,
                null, null, null);
    }
}
