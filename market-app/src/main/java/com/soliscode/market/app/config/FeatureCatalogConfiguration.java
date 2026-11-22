/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;

import org.jspecify.annotations.Nullable;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.soliscode.market.api.ConfigKeyRegistrar;
import com.soliscode.market.api.SystemConfigService;
import com.soliscode.market.api.features.AuxChannelFeature;
import com.soliscode.market.api.features.CrossMultilegFeature;
import com.soliscode.market.api.features.ExecInstFeature;
import com.soliscode.market.api.features.FeatureCategory;
import com.soliscode.market.api.features.FeatureSetHolder;
import com.soliscode.market.api.features.MarketDataFeature;
import com.soliscode.market.api.features.MarketFeatureSet;
import com.soliscode.market.api.features.MassOpFeature;
import com.soliscode.market.api.features.OrderTypeFeature;
import com.soliscode.market.api.features.PegTypeFeature;
import com.soliscode.market.api.features.PostTradeFeature;
import com.soliscode.market.api.features.PreTradeFeature;
import com.soliscode.market.api.features.QuoteFeature;
import com.soliscode.market.api.features.SessionLayerFeature;
import com.soliscode.market.api.features.SideFeature;
import com.soliscode.market.api.features.TifFeature;

/// Wires the resolved [MarketFeatureSet] bean (Feature 034).
///
/// Reads `FeaturesProperties` (`market.features.*`),
/// converts each `List<String>` into a typed `EnumSet<*Feature>`,
/// and publishes the immutable set as a Spring bean. Misspelt enum
/// values produce an `IllegalStateException` at startup naming the
/// misspelt value and listing the legal alternatives.
///
/// The dependency-rule validation lives in [FeatureSetValidator] and is
/// invoked by `MarketConfigValidator`, not here.
@Configuration
public class FeatureCatalogConfiguration {

    /// Creates the configuration class.
    public FeatureCatalogConfiguration() {}

    /// The resolved venue feature catalog. Constructed once at
    /// `ApplicationContext` refresh; immutable thereafter.
    ///
    /// @param features feature catalog properties (carries the `features` block)
    /// @return the resolved feature set
    @Bean
    public MarketFeatureSet marketFeatureSet(final FeaturesProperties features) {
        FeaturesProperties f = features;
        return new MarketFeatureSet(
                parseSet(f.orderTypes(),        OrderTypeFeature.class,     FeatureCategory.ORDER_TYPES),
                parseSet(f.timeInForce(),       TifFeature.class,           FeatureCategory.TIME_IN_FORCE),
                parseSet(f.sides(),             SideFeature.class,          FeatureCategory.SIDES),
                parseSet(f.pegTypes(),          PegTypeFeature.class,       FeatureCategory.PEG_TYPES),
                parseSet(f.execInst(),          ExecInstFeature.class,      FeatureCategory.EXEC_INST),
                parseSet(f.massOperations(),    MassOpFeature.class,        FeatureCategory.MASS_OPERATIONS),
                parseSet(f.quoteManagement(),   QuoteFeature.class,         FeatureCategory.QUOTE_MANAGEMENT),
                parseSet(f.crossAndMultileg(),  CrossMultilegFeature.class, FeatureCategory.CROSS_AND_MULTILEG),
                parseSet(f.postTrade(),         PostTradeFeature.class,     FeatureCategory.POST_TRADE),
                parseSet(f.marketData(),        MarketDataFeature.class,    FeatureCategory.MARKET_DATA),
                parseSet(f.preTrade(),          PreTradeFeature.class,      FeatureCategory.PRE_TRADE),
                parseSet(f.sessionLayer(),      SessionLayerFeature.class,  FeatureCategory.SESSION_LAYER),
                parseSet(f.auxiliaryChannels(), AuxChannelFeature.class,    FeatureCategory.AUXILIARY_CHANNELS));
    }

    /// The mutable [FeatureSetHolder] wrapping the boot catalog (T-0161).
    /// Injected into the session-layer consumers in place of the raw
    /// [MarketFeatureSet] so feature toggles can be reconfigured at runtime.
    ///
    /// @param set the resolved boot-time feature set
    /// @return the live holder
    @Bean
    public FeatureSetHolder featureSetHolder(final MarketFeatureSet set) {
        return new FeatureSetHolder(set);
    }

    /// Boot-seeded typed keys for the runtime-adjustable feature catalog
    /// (T-0161). `defaultValue` = the booted CSV per category so a RESET
    /// restores the booted catalog.
    ///
    /// @param set the resolved boot-time feature set
    /// @return the feature-catalog keys
    @Bean
    public FeatureCatalogKeys featureCatalogKeys(final MarketFeatureSet set) {
        return new FeatureCatalogKeys(set);
    }

    /// Registers the feature-catalog keys with the typed-key catalog.
    ///
    /// @param keys the feature-catalog keys
    /// @return the registrar
    @Bean
    public ConfigKeyRegistrar featureCatalogKeysRegistrar(final FeatureCatalogKeys keys) {
        return keys::all;
    }

    /// Subscribes the holder to runtime feature-catalog changes and registers
    /// the listeners eagerly.
    ///
    /// @param systemConfigService the typed-config service
    /// @param keys the feature-catalog keys
    /// @param holder the live feature-set holder
    /// @return the registered reloader
    @Bean
    public FeatureCatalogConfigReloader featureCatalogConfigReloader(
            final SystemConfigService systemConfigService,
            final FeatureCatalogKeys keys,
            final FeatureSetHolder holder) {
        FeatureCatalogConfigReloader reloader =
                new FeatureCatalogConfigReloader(systemConfigService, keys, holder);
        reloader.register();
        return reloader;
    }

    /// The shared [FeatureSetValidator] bean. Stateless; one shared
    /// instance is sufficient.
    ///
    /// @return a feature-set validator
    @Bean
    public FeatureSetValidator featureSetValidator() {
        return new FeatureSetValidator();
    }

    /// Logs the resolved catalog at startup (Rule R-11). Eager
    /// singleton; runs once at construction time.
    ///
    /// @param set the resolved feature set
    /// @return a startup banner bean (effectively unused except for its
    ///         constructor-time side effect)
    @Bean
    public FeatureCatalogStartupBanner featureCatalogStartupBanner(final MarketFeatureSet set) {
        return new FeatureCatalogStartupBanner(set);
    }

    /// Parses a list of YAML strings into an [EnumSet] of the given enum
    /// type. Misspelt values throw `IllegalStateException` with a message
    /// naming the bad value, the YAML key, and the legal values for that
    /// category.
    ///
    /// @param raw  YAML list (may be `null`)
    /// @param type enum class
    /// @param cat  category for the error message
    /// @param <E>  enum type
    /// @return an `EnumSet` of the parsed values
    static <E extends Enum<E>> EnumSet<E> parseSet(
            final @Nullable List<String> raw,
            final Class<E> type,
            final FeatureCategory cat) {
        EnumSet<E> out = EnumSet.noneOf(type);
        if (raw == null || raw.isEmpty()) {
            return out;
        }
        for (final String s : raw) {
            String normalised = s == null ? "" : s.trim().toUpperCase(Locale.ROOT);
            try {
                out.add(Enum.valueOf(type, normalised));
            } catch (final IllegalArgumentException ex) {
                throw new IllegalStateException(
                        "Unknown value '" + s + "' for market.features."
                                + yamlKey(cat) + "; legal values: "
                                + Arrays.toString(type.getEnumConstants()));
            }
        }
        return out;
    }

    /// Converts a category to its YAML kebab-case key.
    private static String yamlKey(final FeatureCategory cat) {
        return switch (cat) {
            case ORDER_TYPES        -> "order-types";
            case TIME_IN_FORCE      -> "time-in-force";
            case SIDES              -> "sides";
            case PEG_TYPES          -> "peg-types";
            case EXEC_INST          -> "exec-inst";
            case MASS_OPERATIONS    -> "mass-operations";
            case QUOTE_MANAGEMENT   -> "quote-management";
            case CROSS_AND_MULTILEG -> "cross-and-multileg";
            case POST_TRADE         -> "post-trade";
            case MARKET_DATA        -> "market-data";
            case PRE_TRADE          -> "pre-trade";
            case SESSION_LAYER      -> "session-layer";
            case AUXILIARY_CHANNELS -> "auxiliary-channels";
        };
    }
}
